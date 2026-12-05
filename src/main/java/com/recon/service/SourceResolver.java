package com.recon.service;

import com.recon.store.S3Access;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.HeadObjectRequest;
import software.amazon.awssdk.services.s3.model.HeadObjectResponse;
import software.amazon.awssdk.services.s3.model.NoSuchKeyException;
import software.amazon.awssdk.services.s3.model.S3Exception;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.NoSuchElementException;

/**
 * Turns a source reference from a ReconSetup into a local, readable file:
 * <ul>
 *   <li>an upload id (file uploaded through the UI / API, kept under work-dir/uploads),</li>
 *   <li>{@code file:/nas/x.csv} or {@code /nas/x.csv}: a server-side or NAS path under {@code recon.input-root},</li>
 *   <li>{@code s3://bucket/key}: downloaded once to work-dir/spool and re-used while its size and ETag are unchanged.</li>
 * </ul>
 * The resolved location and fingerprint are saved with the job, so later re-reads find the same data.
 */
@Service
public class SourceResolver {
    private final UploadStore uploads;
    private final S3Access s3;
    private final Path spool;

    public SourceResolver(UploadStore uploads, S3Access s3, @Value("${recon.work-dir}") String workDir) {
        this.uploads = uploads;
        this.s3 = s3;
        this.spool = Path.of(workDir, "spool").toAbsolutePath();
    }

    public record Source(String ref, Path path, String fileName, long bytes, long modified, String location) {
        public ReconJob.SourceInfo info() {
            ReconJob.SourceInfo i = new ReconJob.SourceInfo();
            i.ref = ref; i.location = location; i.fileName = fileName; i.bytes = bytes; i.modified = modified;
            i.modifiedAt = modified > 0 ? java.time.Instant.ofEpochMilli(modified).toString() : null;
            return i;
        }
    }

    public static boolean isS3(String ref) { return ref != null && ref.startsWith("s3://"); }

    public static boolean isPath(String ref) {
        return ref != null && (ref.startsWith("file:") || ref.startsWith("/") || ref.matches("^[A-Za-z]:[\\\\/].*"));
    }

    public Source resolve(String ref) throws IOException {
        if (ref == null || ref.isBlank()) throw new IllegalArgumentException("A feed has no baseline or test run file");
        if (isS3(ref)) return s3Source(ref, ref);
        if (isPath(ref)) {
            Path p = uploads.allowedServerPath(ref);
            return local(ref, p, p.getFileName().toString(), "file:" + p);
        }
        UploadStore.Upload u = uploads.get(ref);
        if (isS3(u.location())) return s3Source(ref, u.location());
        return local(ref, u.path(), u.fileName(), u.location());
    }

    /** Re-open a source recorded with a job (possibly on another server or after a restart). */
    public Source reopen(ReconJob.SourceInfo info) throws IOException {
        if (info == null) throw new NoSuchElementException("No source recorded for this feed");
        if (isS3(info.location)) return s3Source(info.ref, info.location);
        if (info.location != null && info.location.startsWith("file:")) {
            Path p = Path.of(info.location.substring(5));
            // only files this server may read (uploads, S3 spool, input roots; symlinks resolved), else re-validate the ref
            if (Files.isRegularFile(p) && uploads.isAllowedLocal(p, spool)) return local(info.ref, p, info.fileName, info.location);
        }
        return resolve(info.ref);
    }

    private static Source local(String ref, Path p, String name, String location) throws IOException {
        return new Source(ref, p, name, Files.size(p), Files.getLastModifiedTime(p).toMillis(), location);
    }

    // ------------------------------------------------------------------ S3
    private Source s3Source(String ref, String uri) throws IOException {
        String[] bk = S3Access.parse(uri);
        if (bk[1].isBlank()) throw new IllegalArgumentException("No object key in " + uri);
        HeadObjectResponse head;
        try {
            head = s3.client().headObject(HeadObjectRequest.builder().bucket(bk[0]).key(bk[1]).build());
        } catch (NoSuchKeyException e) {
            throw new NoSuchElementException("S3 object not found: " + uri);
        } catch (S3Exception e) {
            if (e.statusCode() == 404) throw new NoSuchElementException("S3 object not found: " + uri);
            throw new IOException("Cannot read " + uri + ": " + e.getMessage(), e);
        } catch (RuntimeException e) {
            throw new IOException("Cannot read " + uri + ": " + e.getMessage(), e);
        }
        String etag = head.eTag() == null ? "" : head.eTag();
        Path local = spool.resolve("s3").resolve(bk[0]).resolve(bk[1].replaceAll("[^A-Za-z0-9._/-]", "_")).normalize();
        if (!local.startsWith(spool)) throw new IllegalArgumentException("Bad S3 key: " + uri);
        Path tag = local.resolveSibling(local.getFileName() + ".etag");
        synchronized (this) {
            boolean fresh = Files.isRegularFile(local) && Files.isRegularFile(tag)
                    && Files.readString(tag, StandardCharsets.UTF_8).equals(etag)
                    && Files.size(local) == head.contentLength();
            if (!fresh) {
                Files.createDirectories(local.getParent());
                Path tmp = Files.createTempFile(local.getParent(), "dl-", ".tmp");
                java.security.MessageDigest md = Checksums.sha256();
                try (InputStream in = new java.security.DigestInputStream(
                        s3.client().getObject(GetObjectRequest.builder().bucket(bk[0]).key(bk[1]).build()), md)) {
                    Files.copy(in, tmp, StandardCopyOption.REPLACE_EXISTING);
                    Files.move(tmp, local, StandardCopyOption.REPLACE_EXISTING);
                    Files.writeString(tag, etag, StandardCharsets.UTF_8);
                    uploads.checksums().remember(local, Checksums.hex(md));   // hashed while downloading
                } catch (RuntimeException e) {
                    throw new IOException("Cannot download " + uri + ": " + e.getMessage(), e);
                } finally {
                    Files.deleteIfExists(tmp);
                }
            }
        }
        String name = bk[1].substring(bk[1].lastIndexOf('/') + 1);
        long modified = head.lastModified() == null ? 0 : head.lastModified().toEpochMilli();
        return new Source(ref, local, name, Files.size(local), modified, uri);
    }
}
