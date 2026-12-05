package com.recon.store;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Where finished reconciliations are dumped and reloaded from: one folder (or key prefix) per job id holding
 * named files, e.g. {@code job.json}, {@code results/trades.diff.gz}, {@code src/trades/a-3.bin.gz}.
 *
 * Implementations: {@link LocalDirResultStore} (local disk or a NAS mount shared by several servers) and
 * {@link S3ResultStore} (s3://bucket/prefix). A file becomes visible only when its stream is closed successfully,
 * so readers never see half-written files.
 */
public interface ResultStore {
    Pattern SAFE_ID = Pattern.compile("[A-Za-z0-9_-]{1,64}");
    Pattern SAFE_NAME = Pattern.compile("[A-Za-z0-9._-]+(/[A-Za-z0-9._-]+)*");

    /** Human-readable location, e.g. /mnt/nas/recon/results or s3://bucket/prefix. */
    String location();

    /** Stream to write a file; it is committed (atomically visible) on close. */
    OutputStream create(String jobId, String name) throws IOException;

    /** Read a file; throws {@link java.nio.file.NoSuchFileException} if absent. */
    InputStream open(String jobId, String name) throws IOException;

    boolean exists(String jobId, String name) throws IOException;

    /** Job ids present in the store (any order). */
    List<String> jobIds() throws IOException;

    /** Remove a job and all its files. */
    void deleteJob(String jobId) throws IOException;

    /**
     * Names of the files of a job (or of a reserved area such as {@code _audit}) that start with {@code prefix}
     * (e.g. "review/"), sorted. Empty if none.
     */
    List<String> list(String jobId, String prefix) throws IOException;

    /**
     * Appends bytes to a file, creating it if needed. The local store appends in place; object stores rewrite the
     * object (callers keep one file per node so two servers never append to the same object).
     */
    default void append(String jobId, String name, byte[] bytes) throws IOException {
        byte[] old;
        try (InputStream in = open(jobId, name)) {
            old = in.readAllBytes();
        } catch (java.nio.file.NoSuchFileException e) {
            old = new byte[0];
        }
        try (OutputStream o = create(jobId, name)) {
            o.write(old);
            o.write(bytes);
        }
    }

    /** Delete one file (no error if absent). */
    void delete(String jobId, String name) throws IOException;

    /** Reserved ids (areas that are not jobs, e.g. _audit, _templates) start with an underscore. */
    static boolean isReserved(String id) { return id != null && id.startsWith("_"); }

    static void check(String jobId, String name) {
        if (jobId == null || !SAFE_ID.matcher(jobId).matches()) throw new IllegalArgumentException("Bad job id: " + jobId);
        if (name != null && (!SAFE_NAME.matcher(name).matches() || name.contains("..")))
            throw new IllegalArgumentException("Bad stored file name: " + name);
    }
}
