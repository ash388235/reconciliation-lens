package com.recon.service;

import com.recon.audit.AuditLog;
import com.recon.cli.CliRunner;
import com.recon.engine.DiffRequest;
import com.recon.engine.DiffResult;
import com.recon.review.ReviewService;
import com.recon.security.CurrentUser;
import com.recon.security.ForbiddenException;
import com.recon.security.SecurityProperties;
import com.recon.store.LocalDirResultStore;
import com.recon.store.ResultStore;
import com.recon.store.S3Access;
import com.recon.template.TemplateService;
import com.recon.template.TemplateStore;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.json.JsonMapper;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintStream;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.CountDownLatch;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Detail rows not kept (memory / row cap) count as unexplained everywhere (counts, deltas, CLI FAIL_TRUNCATED);
 * jobs interrupted by a restart are re-queued or failed; queued and running jobs can be cancelled.
 */
class TruncationAndRecoveryTest {
    @TempDir Path tmp;
    private final JsonMapper json = JsonMapper.builder().build();
    private final List<JobService> started = new ArrayList<>();

    record Node(JobService jobs, ReviewService review, UploadStore uploads, FeedStore feeds, JobRepository repo, ResultStore store,
                TemplateService templates) {}

    Node node(int maxDetail, DiffRunner runner, int maxConcurrent, String nodeId) throws Exception {
        String work = tmp.resolve("work").toString();
        UploadStore uploads = new UploadStore(work, "");
        SourceResolver resolver = new SourceResolver(uploads, new S3Access("", "", false), work);
        ResultStore store = new LocalDirResultStore(tmp.resolve("store"));
        JobRepository repo = new JobRepository(store, json);
        JobService js = new JobService(runner, uploads, resolver, repo, work, 32, 2, maxDetail, 200_000, 0.25, 20, 5, 0.5, 500,
                "partitions", 120, 0, maxConcurrent, nodeId, false);
        started.add(js);
        CurrentUser user = new CurrentUser(new SecurityProperties());
        AuditLog audit = new AuditLog(store, json, user);
        TemplateStore ts = new TemplateStore(store, json);
        ReviewService rs = new ReviewService(store, json, audit, user, ts, js, false, 0);
        TemplateService tpl = new TemplateService(ts, js, audit, user, json);
        return new Node(js, rs, uploads, new FeedStore(work, json), repo, store, tpl);
    }

    @AfterEach
    void stop() {
        started.forEach(j -> { try { var m = JobService.class.getDeclaredMethod("stop"); m.setAccessible(true); m.invoke(j); } catch (Exception ignored) { } });
    }

    static ReconJob await(JobService js, String id, ReconJob.Status want) throws InterruptedException {
        for (int i = 0; i < 600; i++) {
            ReconJob j = js.get(id);
            if (j.status == want) return j;
            if (j.terminal() && j.status != want) fail("job ended " + j.status + ": " + j.error);
            Thread.sleep(50);
        }
        fail("job did not reach " + want);
        return null;
    }

    private static ReviewService.AnnotationRequest ann(String type, String feed, List<String> keys, String status) {
        ReviewService.AnnotationRequest r = new ReviewService.AnnotationRequest();
        r.type = type; r.feed = feed; r.keys = keys; r.status = status; r.comment = "reviewed";
        return r;
    }

    private static long n(Object o) { return ((Number) o).longValue(); }

    @Test
    @SuppressWarnings("unchecked")
    void rowsNotKeptCountAsUnexplainedUntilTheWholeFeedIsReviewed() throws Exception {
        Node nd = node(3, new LocalDiffRunner(), 2, "");
        ReconSetup s = new DemoData(nd.uploads(), nd.feeds()).setup();
        ReconJob job = await(nd.jobs(), nd.jobs().submit(s, "alice").id, ReconJob.Status.DONE);
        DiffResult r = job.result("trades");
        long exact = r.matchedWithDiffs + r.onlyInA + r.onlyInB;
        assertTrue(r.issuesNotKept() > 0, "detail rows capped at 3 per category");
        assertEquals(exact - r.diffRows.size() - r.onlyARows.size() - r.onlyBRows.size(), r.issuesNotKept());

        Map<String, Object> c = nd.review().counts(job, "trades", ResultViews.Scope.ALL);
        assertEquals(exact, n(c.get("rowsWithIssues")), "exact engine count, not the kept rows");
        assertEquals(exact, n(c.get("unexplained")));
        assertEquals(r.issuesNotKept(), n(c.get("rowsNotKept")));
        assertEquals(Boolean.TRUE, c.get("truncated"));
        // nothing reviewed: the unexplained change is the exact total change
        int ri = r.compareColumns.indexOf("rwa");
        BigDecimal total = r.totalsB[ri].subtract(r.totalsA[ri]);
        Map<String, String> ud = (Map<String, String>) c.get("unexplainedDeltas");
        assertEquals(0, total.compareTo(new BigDecimal(ud.get("rwa"))), ud + " vs " + total);

        // review every kept row as expected ("Review all rows in this view"): the rows not kept stay unexplained
        ResultIndex ix = job.index("trades");
        List<String> kept = ix.all().stream().filter(ResultIndex.Entry::hasIssue).map(ResultIndex.Entry::key).toList();
        CurrentUser.as("bob", () -> nd.review().annotate(job, ann("ROW", "trades", kept, "EXPECTED")));
        c = nd.review().counts(job, "trades", ResultViews.Scope.ALL);
        assertEquals(exact, n(c.get("rowsWithIssues")));
        assertEquals(r.issuesNotKept(), n(c.get("unexplained")), "rows not kept are unexplained");
        assertEquals(r.issuesNotKept(), n(c.get("notKeptUnexplained")));
        BigDecimal keptDelta = BigDecimal.ZERO;
        for (ResultIndex.Entry e : ix.all()) if (e.hasIssue()) { BigDecimal d = ix.delta(e, "rwa"); if (d != null) keptDelta = keptDelta.add(d); }
        ud = (Map<String, String>) c.get("unexplainedDeltas");
        BigDecimal expect = total.subtract(keptDelta);
        assertEquals(0, expect.compareTo(new BigDecimal(ud.getOrDefault("rwa", "0"))), "exact total minus reviewed kept rows: " + ud);
        Map<String, Object> jr = nd.review().jobReview(job);
        assertTrue(n(jr.get("unexplained")) >= r.issuesNotKept());
        assertTrue(n(jr.get("notKeptUnexplained")) >= r.issuesNotKept());

        // only a review of the whole feed covers them
        ReviewService.AnnotationRequest feed = new ReviewService.AnnotationRequest();
        feed.type = "FEED"; feed.feed = "trades"; feed.status = "EXPLAINED"; feed.comment = "whole feed checked offline";
        CurrentUser.as("bob", () -> nd.review().annotate(job, feed));
        c = nd.review().counts(job, "trades", ResultViews.Scope.ALL);
        assertEquals(0, n(c.get("unexplained")));
        assertEquals(0, n(c.get("notKeptUnexplained")));
        assertEquals("FEED", c.get("notKeptCoveredBy"));
        assertEquals(exact, n(c.get("rowsWithIssues")));
    }

    @Test
    void cliFailsTruncatedUnlessAllowed() throws Exception {
        Node nd = node(3, new LocalDiffRunner(), 2, "");
        CliRunner cli = new CliRunner(nd.jobs(), nd.templates(), nd.review(), nd.uploads(), json);
        ReconSetup s = new DemoData(nd.uploads(), nd.feeds()).setup();
        Path setup = tmp.resolve("setup.json");
        Files.write(setup, json.writeValueAsBytes(s));
        Path out = tmp.resolve("out1");
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        int code = cli.run(new String[]{"--cli", "--setup=" + setup, "--out=" + out, "--user=ci"}, new PrintStream(o), new PrintStream(new ByteArrayOutputStream()));
        String sum = Files.readString(out.resolve("summary.json"));
        assertEquals(1, code, sum);
        // data quality of the demo is clean; the rows not kept fail before the (also unexplained) kept rows
        assertTrue(sum.contains("\"verdict\" : \"FAIL_TRUNCATED\""), sum);
        assertTrue(sum.contains("not kept for row-level review"), sum);
        assertTrue(sum.contains("\"runBy\" : \"ci (via CLI"), "OS identity recorded with the --user name: " + sum);

        // allowed: within thresholds, with a reason line
        Path th = tmp.resolve("th.json");
        Files.writeString(th, "{\"allowTruncated\": true, \"maxUnexplainedRows\": 100000}");
        Path out2 = tmp.resolve("out2");
        code = cli.run(new String[]{"--cli", "--setup=" + setup, "--out=" + out2, "--thresholds=" + th}, new PrintStream(new ByteArrayOutputStream()), new PrintStream(new ByteArrayOutputStream()));
        String sum2 = Files.readString(out2.resolve("summary.json"));
        assertEquals(0, code, sum2);
        assertTrue(sum2.contains("\"verdict\" : \"WITHIN_THRESHOLDS\""), sum2);
        assertTrue(sum2.contains("allowed by {\\\"allowTruncated\\\": true}"), sum2);
    }

    @Test
    void cliIdentityNamesOsAndCiUser() {
        CliRunner.Identity id = CliRunner.identity("alice", "builder", Map.of("GITHUB_ACTOR", "octo"));
        assertEquals("alice (via CLI as builder, CI user octo)", id.runBy());
        assertEquals(List.of("alice", "builder", "octo"), id.names());
        assertEquals("builder (via CLI)", CliRunner.identity(null, "builder", Map.of()).runBy());
        ReconJob j = new ReconJob("x", new ReconSetup());
        j.runBy = id.runBy();
        j.runIdentities.addAll(id.names());
        assertTrue(j.ranBy("builder") && j.ranBy("ALICE") && j.ranBy("octo"), "four-eyes: each identity ran it");
        assertFalse(j.ranBy("carol"));
    }

    /** A runner that blocks until released (or interrupted), to have a RUNNING and a QUEUED job. */
    static final class Blocking implements DiffRunner {
        final CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);

        @Override
        public DiffResult run(DiffRequest request, java.util.function.Consumer<String> progress) throws IOException {
            entered.countDown();
            try {
                release.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("Interrupted", e);
            }
            return new LocalDiffRunner().run(request, progress);
        }
    }

    @Test
    void cancelQueuedAndRunningJobs() throws Exception {
        Blocking b = new Blocking();
        Node nd = node(1_000_000, b, 1, "");
        ReconSetup s1 = new DemoData(nd.uploads(), nd.feeds()).setup();
        ReconSetup s2 = new DemoData(nd.uploads(), nd.feeds()).setup();
        ReconJob running = nd.jobs().submit(s1, "alice");
        ReconJob queued = nd.jobs().submit(s2, "alice");
        assertTrue(b.entered.await(10, java.util.concurrent.TimeUnit.SECONDS));
        assertEquals(ReconJob.Status.RUNNING, running.status);
        assertEquals(ReconJob.Status.QUEUED, queued.status, "one job at a time (recon.max-concurrent-jobs=1)");
        assertEquals(1, nd.jobs().maxConcurrentJobs());

        // an analyst may cancel only own jobs; an admin any
        assertThrows(ForbiddenException.class, () -> nd.jobs().cancel(queued.id, "mallory", false));
        nd.jobs().cancel(queued.id, "alice", false);
        assertEquals(ReconJob.Status.CANCELLED, queued.status);
        assertEquals("alice", queued.cancelledBy);

        nd.jobs().cancel(running.id, "root", true);
        ReconJob r = await(nd.jobs(), running.id, ReconJob.Status.CANCELLED);
        assertTrue(r.error.contains("Cancelled by root"), r.error);
        assertThrows(IllegalStateException.class, () -> nd.jobs().cancel(running.id, "root", true), "already cancelled");

        // persisted: a fresh server sees CANCELLED, and can run it again as a new job
        b.release.countDown();
        Node nd2 = node(1_000_000, new LocalDiffRunner(), 2, "");
        assertEquals(ReconJob.Status.CANCELLED, nd2.jobs().get(queued.id).status);
        ReconJob again = nd2.jobs().rerun(running.id, "alice");
        assertNotEquals(running.id, again.id);
        await(nd2.jobs(), again.id, ReconJob.Status.DONE);
    }

    @Test
    void restartRequeuesQueuedJobsAndFailsInterruptedRunningJobs() throws Exception {
        Node nd = node(1_000_000, new LocalDiffRunner(), 2, "node-a");
        ReconSetup setup = new DemoData(nd.uploads(), nd.feeds()).setup();
        setup.normalise();
        // what the previous process of this node left behind: one job QUEUED, one RUNNING
        ReconJob q = new ReconJob("q0000001", setup);
        q.runBy = "alice";
        q.status = ReconJob.Status.QUEUED;
        nd.repo().saveMeta(q, "node-a");
        ReconJob rn = new ReconJob("r0000001", nd.repo().copySetup(setup));
        rn.runBy = "alice";
        rn.status = ReconJob.Status.RUNNING;
        rn.started = Instant.now();
        nd.repo().saveMeta(rn, "node-a");
        // a job of another node that is alive (fresh heartbeat): left alone
        ReconJob live = new ReconJob("l0000001", nd.repo().copySetup(setup));
        live.runBy = "carol";
        live.status = ReconJob.Status.RUNNING;
        nd.repo().saveMeta(live, "node-b");
        // a job of a node that died long ago (stale heartbeat): failed
        ReconJob dead = new ReconJob("d0000001", nd.repo().copySetup(setup));
        dead.runBy = "dave";
        dead.status = ReconJob.Status.RUNNING;
        nd.repo().saveMeta(dead, "node-c");
        staleHeartbeat(nd.store(), "d0000001");

        int[] res = nd.jobs().recover();
        assertEquals(1, res[0], "the queued job is queued again");
        assertEquals(2, res[1], "own running job and the dead node's job are failed");
        ReconJob qd = await(nd.jobs(), "q0000001", ReconJob.Status.DONE);
        assertEquals("alice", qd.runBy);
        ReconJob rf = nd.jobs().get("r0000001");
        assertEquals(ReconJob.Status.FAILED, rf.status);
        assertEquals(JobService.INTERRUPTED, rf.error);
        assertEquals(ReconJob.Status.FAILED, nd.jobs().get("d0000001").status);

        // persisted: a server started later reads FAILED / DONE, not RUNNING
        Node later = node(1_000_000, new LocalDiffRunner(), 2, "node-z");
        assertEquals(ReconJob.Status.FAILED, later.repo().load("r0000001").status);
        assertEquals(ReconJob.Status.DONE, later.repo().load("q0000001").status);
        assertEquals(ReconJob.Status.RUNNING, later.repo().load("l0000001").status, "a live node's job is not touched");
    }

    @Test
    void orphanScratchIsRemovedAtStartup() throws Exception {
        Path work = tmp.resolve("solo");
        Path orphan = work.resolve("tmp").resolve("parts-123");
        Files.createDirectories(orphan);
        Files.writeString(orphan.resolve("a-0.bin"), "x");
        UploadStore uploads = new UploadStore(work.toString(), "");
        JobService js = new JobService(new LocalDiffRunner(), uploads, new SourceResolver(uploads, new S3Access("", "", false), work.toString()),
                new JobRepository(new LocalDirResultStore(tmp.resolve("store2")), json), work.toString(), 32, 2, 1000, 1000, 0.25, 20, 5, 0.5, 500,
                "partitions", 120, 0, 3, "", false);
        started.add(js);
        assertFalse(Files.exists(orphan), "scratch of a dead run removed");
        assertEquals(3, js.maxConcurrentJobs());
    }

    private void staleHeartbeat(ResultStore store, String id) throws IOException {
        String meta;
        try (var in = store.open(id, JobRepository.META)) { meta = new String(in.readAllBytes(), StandardCharsets.UTF_8); }
        meta = meta.replaceAll("\"heartbeat\":\"[^\"]+\"", "\"heartbeat\":\"2020-01-01T00:00:00Z\"");
        try (OutputStream o = store.create(id, JobRepository.META)) { o.write(meta.getBytes(StandardCharsets.UTF_8)); }
    }
}
