package com.recon.store;

import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.*;

import java.io.*;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * Result store in S3 (or any S3-compatible object store): s3://bucket/prefix/&lt;jobId&gt;/&lt;name&gt;.
 * Writes are spooled to a local temp file and uploaded on close (an object appears atomically when the PUT ends).
 */
public class S3ResultStore implements ResultStore {
    private final S3Access s3;
    private final String bucket;
    private final String prefix;
    private final Path spool;

    public S3ResultStore(S3Access s3, String uri, Path spool) throws IOException {
        String[] bk = S3Access.parse(uri);
        this.s3 = s3;
        this.bucket = bk[0];
        String p = bk[1];
        while (p.startsWith("/")) p = p.substring(1);
        if (!p.isEmpty() && !p.endsWith("/")) p += "/";
        this.prefix = p;
        this.spool = spool;
        Files.createDirectories(spool);
    }

    private S3Client c() { return s3.client(); }

    private String key(String jobId, String name) {
        ResultStore.check(jobId, name);
        return prefix + jobId + "/" + name;
    }

    @Override
    public String location() { return "s3://" + bucket + "/" + prefix; }

    @Override
    public OutputStream create(String jobId, String name) throws IOException {
        String key = key(jobId, name);
        Path tmp = Files.createTempFile(spool, "put-", ".tmp");
        OutputStream out = new BufferedOutputStream(Files.newOutputStream(tmp), 1 << 16);
        return new FilterOutputStream(out) {
            private boolean closed;

            @Override
            public void write(byte[] b, int off, int len) throws IOException { out.write(b, off, len); }

            @Override
            public void close() throws IOException {
                if (closed) return;
                closed = true;
                try {
                    out.close();
                    c().putObject(PutObjectRequest.builder().bucket(bucket).key(key).build(), RequestBody.fromFile(tmp));
                } catch (RuntimeException e) {
                    throw new IOException("Could not write " + location() + jobId + "/" + name + ": " + e.getMessage(), e);
                } finally {
                    Files.deleteIfExists(tmp);
                }
            }
        };
    }

    @Override
    public InputStream open(String jobId, String name) throws IOException {
        try {
            return c().getObject(GetObjectRequest.builder().bucket(bucket).key(key(jobId, name)).build());
        } catch (NoSuchKeyException e) {
            throw new NoSuchFileException(location() + jobId + "/" + name);
        } catch (RuntimeException e) {
            throw new IOException("Could not read " + location() + jobId + "/" + name + ": " + e.getMessage(), e);
        }
    }

    @Override
    public boolean exists(String jobId, String name) throws IOException {
        try {
            c().headObject(HeadObjectRequest.builder().bucket(bucket).key(key(jobId, name)).build());
            return true;
        } catch (NoSuchKeyException e) {
            return false;
        } catch (S3Exception e) {
            if (e.statusCode() == 404) return false;
            throw new IOException(e.getMessage(), e);
        }
    }

    @Override
    public List<String> jobIds() throws IOException {
        List<String> out = new ArrayList<>();
        try {
            String token = null;
            do {
                ListObjectsV2Response r = c().listObjectsV2(ListObjectsV2Request.builder().bucket(bucket).prefix(prefix)
                        .delimiter("/").continuationToken(token).build());
                for (CommonPrefix cp : r.commonPrefixes()) {
                    String id = cp.prefix().substring(prefix.length());
                    if (id.endsWith("/")) id = id.substring(0, id.length() - 1);
                    if (SAFE_ID.matcher(id).matches()) out.add(id);
                }
                token = Boolean.TRUE.equals(r.isTruncated()) ? r.nextContinuationToken() : null;
            } while (token != null);
        } catch (RuntimeException e) {
            throw new IOException("Could not list " + location() + ": " + e.getMessage(), e);
        }
        return out;
    }

    @Override
    public List<String> list(String jobId, String filePrefix) throws IOException {
        ResultStore.check(jobId, null);
        String p = prefix + jobId + "/";
        List<String> out = new ArrayList<>();
        try {
            String token = null;
            do {
                ListObjectsV2Response r = c().listObjectsV2(ListObjectsV2Request.builder().bucket(bucket)
                        .prefix(p + (filePrefix == null ? "" : filePrefix)).continuationToken(token).build());
                for (S3Object o : r.contents()) out.add(o.key().substring(p.length()));
                token = Boolean.TRUE.equals(r.isTruncated()) ? r.nextContinuationToken() : null;
            } while (token != null);
        } catch (RuntimeException e) {
            throw new IOException("Could not list " + p + ": " + e.getMessage(), e);
        }
        out.sort(null);
        return out;
    }

    @Override
    public void delete(String jobId, String name) throws IOException {
        try {
            c().deleteObject(DeleteObjectRequest.builder().bucket(bucket).key(key(jobId, name)).build());
        } catch (RuntimeException e) {
            throw new IOException("Could not delete " + location() + jobId + "/" + name + ": " + e.getMessage(), e);
        }
    }

    @Override
    public void deleteJob(String jobId) throws IOException {
        ResultStore.check(jobId, null);
        String p = prefix + jobId + "/";
        try {
            String token = null;
            do {
                ListObjectsV2Response r = c().listObjectsV2(ListObjectsV2Request.builder().bucket(bucket).prefix(p).continuationToken(token).build());
                List<ObjectIdentifier> ids = r.contents().stream().map(o -> ObjectIdentifier.builder().key(o.key()).build()).toList();
                if (!ids.isEmpty())
                    c().deleteObjects(DeleteObjectsRequest.builder().bucket(bucket).delete(Delete.builder().objects(ids).build()).build());
                token = Boolean.TRUE.equals(r.isTruncated()) ? r.nextContinuationToken() : null;
            } while (token != null);
        } catch (RuntimeException e) {
            throw new IOException("Could not delete " + p + ": " + e.getMessage(), e);
        }
    }
}
