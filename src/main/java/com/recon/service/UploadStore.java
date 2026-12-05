package com.recon.service;

import com.recon.engine.DatasetReaders;
import com.recon.engine.FeedConfig;
import com.recon.engine.RowReader;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/** Stores uploaded feed files on disk and gives quick previews of them. */
@Service
public class UploadStore {
    /** location: where the data really lives (file:/..., or s3://... for an object spooled to local disk). */
    public record Upload(String id, String fileName, Path path, long bytes, String location) {}

    public record Preview(String uploadId, String fileName, long bytes, boolean excel, String delimiter,
                          List<String> sheets, List<String> headers, List<String[]> rows, Map<String, Boolean> looksNumeric) {}

    private final Path dir;
    private final List<Path> inputRoots = new ArrayList<>();
    private final Map<String, Upload> uploads = new ConcurrentHashMap<>();
    private final Checksums checksums;

    public UploadStore(@Value("${recon.work-dir}") String workDir,
                       @Value("${recon.input-root:}") String inputRoot) throws IOException {
        this.dir = Path.of(workDir, "uploads").toAbsolutePath();
        Files.createDirectories(dir);
        this.checksums = new Checksums(Path.of(workDir, "checksums").toAbsolutePath());
        if (inputRoot != null)
            for (String r : inputRoot.split(","))
                if (!r.isBlank()) inputRoots.add(real(Path.of(r.trim())));
    }

    /** Real path (symlinks resolved) when it exists, else the normalised absolute path. */
    static Path real(Path p) {
        try {
            return p.toRealPath();
        } catch (IOException e) {
            return p.toAbsolutePath().normalize();
        }
    }

    public Checksums checksums() { return checksums; }

    /** True if a local file is one this server may read: an upload, or a file under recon.input-root (symlinks resolved). */
    public boolean isAllowedLocal(Path p, Path... extraRoots) {
        Path r = real(p);
        if (r.startsWith(real(dir))) return true;
        for (Path x : extraRoots) if (r.startsWith(real(x))) return true;
        return inputRoots.stream().anyMatch(r::startsWith);
    }

    public Upload save(MultipartFile file) throws IOException {
        String name = Optional.ofNullable(file.getOriginalFilename()).orElse("file");
        try (InputStream in = file.getInputStream()) {
            return save(in, name);
        }
    }

    public Upload save(InputStream in, String originalName) throws IOException {
        String id = UUID.randomUUID().toString();
        String safe = Path.of(originalName).getFileName().toString().replaceAll("[^A-Za-z0-9._-]", "_");
        Path p = dir.resolve(id + "_" + safe);
        java.security.MessageDigest md = Checksums.sha256();
        try (java.security.DigestInputStream din = new java.security.DigestInputStream(in, md)) {
            Files.copy(din, p, StandardCopyOption.REPLACE_EXISTING);
        }
        checksums.remember(p, Checksums.hex(md));         // hashed while spooling: no second pass for the audit trail
        Upload u = new Upload(id, originalName, p, Files.size(p), "file:" + p);
        uploads.put(id, u);
        return u;
    }

    /**
     * A server-side / NAS path, accepted only under one of the recon.input-root folders (comma-separated).
     * Accepts "file:/x/y.csv" or a plain path.
     */
    public Path allowedServerPath(String serverPath) {
        if (inputRoots.isEmpty())
            throw new IllegalArgumentException("Server-side paths are disabled. Set recon.input-root to allow them.");
        String sp = serverPath.startsWith("file:") ? serverPath.substring(5) : serverPath;
        if (sp.startsWith("//")) sp = sp.substring(1);        // file:///x -> //x -> /x
        Path p = Path.of(sp).toAbsolutePath().normalize();
        boolean under = false;
        if (inputRoots.stream().anyMatch(p::startsWith) && Files.isRegularFile(p)) {
            // symlink-safe: the real file (links resolved) must also sit under a real input root
            try {
                Path r = p.toRealPath();
                under = inputRoots.stream().anyMatch(r::startsWith);
                p = r;
            } catch (IOException e) {
                under = false;
            }
        }
        if (!under || !Files.isRegularFile(p))
            throw new IllegalArgumentException("File not found under " + inputRoots + ": " + serverPath);
        return p;
    }

    /** Use a file already on the server (for very large feeds). Only allowed under recon.input-root. */
    public Upload register(String serverPath) throws IOException {
        Path p = allowedServerPath(serverPath);
        return register(p, p.getFileName().toString(), "file:" + p);
    }

    /** Register a local file (e.g. an S3 object spooled to disk) under a new upload id. */
    public Upload register(Path p, String fileName, String location) throws IOException {
        String id = UUID.randomUUID().toString();
        Upload u = new Upload(id, fileName, p, Files.size(p), location);
        uploads.put(id, u);
        return u;
    }

    public Upload get(String id) {
        Upload u = id == null ? null : uploads.get(id);
        if (u == null && id != null && id.matches("[0-9a-fA-F-]{36}")) u = findOnDisk(id);
        if (u == null) throw new NoSuchElementException("Upload " + id + " not found");
        return u;
    }

    /** Uploads are files named <id>_<name> in the uploads folder, so they survive a restart (or live on a NAS). */
    private Upload findOnDisk(String id) {
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(dir, id + "_*")) {
            for (Path p : ds) {
                if (!Files.isRegularFile(p)) continue;
                String name = p.getFileName().toString().substring(id.length() + 1);
                Upload u = new Upload(id, name, p, Files.size(p), "file:" + p);
                uploads.put(id, u);
                return u;
            }
        } catch (IOException ignored) { }
        return null;
    }

    public Preview preview(String id, String delimiter, String sheet, int maxRows) throws IOException {
        Upload u = get(id);
        FeedConfig cfg = new FeedConfig();
        cfg.delimiter = delimiter;
        cfg.sheet = sheet;
        boolean excel = DatasetReaders.isExcel(u.fileName());
        String resolved = excel ? null : DatasetReaders.resolveDelimiter(delimiter, u.path(), cfg.encoding);
        List<String> sheets = excel ? DatasetReaders.sheetNames(u.path()) : List.of();
        List<String[]> rows = new ArrayList<>();
        List<String> headers;
        try (RowReader r = DatasetReaders.open(u.path(), u.fileName(), cfg)) {
            headers = r.headers();
            String[] row;
            while (rows.size() < maxRows && (row = r.next()) != null) rows.add(row);
        }
        Map<String, Boolean> numeric = new LinkedHashMap<>();
        for (int i = 0; i < headers.size(); i++) {
            boolean any = false, all = true;
            for (String[] row : rows) {
                String v = row[i].trim();
                if (v.isEmpty()) continue;
                any = true;
                if (com.recon.engine.CellComparer.parse(v) == null) { all = false; break; }
            }
            numeric.put(headers.get(i), any && all);
        }
        return new Preview(id, u.fileName(), u.bytes(), excel, resolved, sheets, headers, rows, numeric);
    }
}
