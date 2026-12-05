package com.recon.service;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * SHA-256 fingerprints of input files for the audit trail. Uploads and S3 downloads are hashed while they are
 * written (no extra pass); other files are hashed once and remembered (in memory and in work-dir/checksums) for as
 * long as their size and modification time do not change.
 */
public final class Checksums {
    private final Path dir;
    private final Map<String, String> memory = new ConcurrentHashMap<>();

    public Checksums(Path dir) {
        this.dir = dir;
        try { Files.createDirectories(dir); } catch (IOException ignored) { }
    }

    public static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    public static String hex(MessageDigest md) { return HexFormat.of().formatHex(md.digest()); }

    private static String stamp(Path p) throws IOException {
        return Files.size(p) + " " + Files.getLastModifiedTime(p).toMillis();
    }

    private Path entry(Path p) {
        MessageDigest md = sha256();
        md.update(p.toAbsolutePath().normalize().toString().getBytes(StandardCharsets.UTF_8));
        return dir.resolve(hex(md).substring(0, 40) + ".txt");
    }

    /** Remember a hash computed while the file was written. */
    public void remember(Path p, String sha) {
        try {
            String line = stamp(p) + " " + sha;
            memory.put(p.toAbsolutePath().normalize().toString(), line);
            Files.writeString(entry(p), line, StandardCharsets.UTF_8);
        } catch (IOException ignored) { }
    }

    /** Known hash if the file has not changed since it was hashed, else null. */
    public String cached(Path p) {
        try {
            String st = stamp(p);
            String line = memory.get(p.toAbsolutePath().normalize().toString());
            if (line == null) {
                Path e = entry(p);
                if (Files.isRegularFile(e)) line = Files.readString(e, StandardCharsets.UTF_8).trim();
            }
            if (line != null && line.startsWith(st + " ")) return line.substring(st.length() + 1);
        } catch (IOException ignored) { }
        return null;
    }

    /** Hash of a file (cached when unchanged). */
    public String sha256(Path p) throws IOException {
        String c = cached(p);
        if (c != null) return c;
        MessageDigest md = sha256();
        byte[] buf = new byte[1 << 16];
        try (InputStream in = Files.newInputStream(p)) {
            int n;
            while ((n = in.read(buf)) > 0) md.update(buf, 0, n);
        }
        String h = hex(md);
        remember(p, h);
        return h;
    }
}
