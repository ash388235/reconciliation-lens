package com.recon.store;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Contract test for result stores. The S3 variant runs only when RECON_TEST_S3_ENDPOINT points at an
 * S3-compatible server with bucket RECON_TEST_S3_BUCKET (e.g. moto_server or MinIO; credentials from the
 * default AWS chain, e.g. AWS_ACCESS_KEY_ID / AWS_SECRET_ACCESS_KEY).
 */
class ResultStoreTest {
    @TempDir Path tmp;

    @Test
    void localDir() throws Exception {
        contract(new LocalDirResultStore(tmp.resolve("store")));
    }

    @Test
    void s3() throws Exception {
        String endpoint = System.getenv("RECON_TEST_S3_ENDPOINT");
        assumeTrue(endpoint != null && !endpoint.isBlank(), "RECON_TEST_S3_ENDPOINT not set");
        String bucket = System.getenv().getOrDefault("RECON_TEST_S3_BUCKET", "recon-test");
        S3Access s3 = new S3Access("us-east-1", endpoint, true);
        contract(new S3ResultStore(s3, "s3://" + bucket + "/t" + System.nanoTime(), tmp.resolve("spool")));
    }

    private static void contract(ResultStore st) throws Exception {
        assertTrue(st.jobIds().isEmpty());
        try (OutputStream o = st.create("job1", "results/x.diff.gz")) { o.write("hello".getBytes(StandardCharsets.UTF_8)); }
        try (OutputStream o = st.create("job1", "job.json")) { o.write("{}".getBytes(StandardCharsets.UTF_8)); }
        try (OutputStream o = st.create("job2", "job.json")) { o.write("{\"a\":1}".getBytes(StandardCharsets.UTF_8)); }
        try (OutputStream o = st.create("job2", "job.json")) { o.write("{\"a\":2}".getBytes(StandardCharsets.UTF_8)); }   // overwrite
        assertEquals(List.of("job1", "job2"), st.jobIds().stream().sorted().toList());
        assertTrue(st.exists("job1", "results/x.diff.gz"));
        assertFalse(st.exists("job1", "nope"));
        try (InputStream in = st.open("job2", "job.json")) { assertEquals("{\"a\":2}", new String(in.readAllBytes(), StandardCharsets.UTF_8)); }
        assertThrows(NoSuchFileException.class, () -> st.open("job1", "missing.json").close());
        assertThrows(IllegalArgumentException.class, () -> st.create("../x", "job.json"));
        assertThrows(IllegalArgumentException.class, () -> st.create("job1", "../../etc/passwd"));
        // list, append (append-only logs), delete one file
        st.append("job2", "review/n1.jsonl", "a\n".getBytes(StandardCharsets.UTF_8));
        st.append("job2", "review/n1.jsonl", "b\n".getBytes(StandardCharsets.UTF_8));
        st.append("job2", "review/n2.jsonl", "c\n".getBytes(StandardCharsets.UTF_8));
        try (InputStream in = st.open("job2", "review/n1.jsonl")) { assertEquals("a\nb\n", new String(in.readAllBytes(), StandardCharsets.UTF_8)); }
        assertEquals(List.of("review/n1.jsonl", "review/n2.jsonl"), st.list("job2", "review/"));
        assertEquals(List.of("job.json", "review/n1.jsonl", "review/n2.jsonl"), st.list("job2", null));
        assertEquals(List.of(), st.list("nojob", "review/"));
        st.delete("job2", "review/n2.jsonl");
        st.delete("job2", "review/absent.jsonl");
        assertEquals(List.of("review/n1.jsonl"), st.list("job2", "review/"));
        st.deleteJob("job1");
        assertEquals(List.of("job2"), st.jobIds());
        assertFalse(st.exists("job1", "job.json"));
    }
}
