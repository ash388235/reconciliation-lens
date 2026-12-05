package com.recon.service;

import com.recon.engine.DatasetReaders;
import com.recon.engine.FeedConfig;
import com.recon.engine.RowReader;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/** Stores uploaded feed files on disk and gives quick previews of them. */
@Service
public class UploadStore {
    public record Upload(String id, String fileName, Path path, long bytes) {}

    public record Preview(String uploadId, String fileName, long bytes, boolean excel, String delimiter,
                          List<String> sheets, List<String> headers, List<String[]> rows, Map<String, Boolean> looksNumeric) {}

    private final Path dir;
    private final Path inputRoot;
    private final Map<String, Upload> uploads = new ConcurrentHashMap<>();

    public UploadStore(@Value("${recon.work-dir}") String workDir,
                       @Value("${recon.input-root:}") String inputRoot) throws IOException {
        this.dir = Path.of(workDir, "uploads").toAbsolutePath();
        Files.createDirectories(dir);
        this.inputRoot = inputRoot == null || inputRoot.isBlank() ? null : Path.of(inputRoot).toAbsolutePath().normalize();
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
        Files.copy(in, p, StandardCopyOption.REPLACE_EXISTING);
        Upload u = new Upload(id, originalName, p, Files.size(p));
        uploads.put(id, u);
        return u;
    }

    /** Use a file already on the server (for very large feeds). Only allowed under recon.input-root. */
    public Upload register(String serverPath) throws IOException {
        if (inputRoot == null)
            throw new IllegalArgumentException("Server-side paths are disabled. Set recon.input-root to allow them.");
        Path p = Path.of(serverPath).toAbsolutePath().normalize();
        if (!p.startsWith(inputRoot) || !Files.isRegularFile(p))
            throw new IllegalArgumentException("File not found under " + inputRoot + ": " + serverPath);
        String id = UUID.randomUUID().toString();
        Upload u = new Upload(id, p.getFileName().toString(), p, Files.size(p));
        uploads.put(id, u);
        return u;
    }

    public Upload get(String id) {
        Upload u = id == null ? null : uploads.get(id);
        if (u == null) throw new NoSuchElementException("Upload " + id + " not found (uploads are kept until restart)");
        return u;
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
