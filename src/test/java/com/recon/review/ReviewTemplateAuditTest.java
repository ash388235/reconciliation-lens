package com.recon.review;

import com.recon.audit.AuditLog;
import com.recon.audit.JobAuditListener;
import com.recon.security.CurrentUser;
import com.recon.security.ForbiddenException;
import com.recon.security.SecurityProperties;
import com.recon.service.*;
import com.recon.store.LocalDirResultStore;
import com.recon.store.ResultStore;
import com.recon.store.S3Access;
import com.recon.template.Template;
import com.recon.template.TemplateRule;
import com.recon.template.TemplateService;
import com.recon.template.TemplateStore;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.json.JsonMapper;

import java.nio.file.Path;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Review / sign-off / templates / audit at service level on the Basel demo, with "restarts" (fresh services on the
 * same result store) to prove annotations, sign-offs, templates, rules and audit events are persisted.
 */
class ReviewTemplateAuditTest {
    @TempDir Path tmp;
    private final JsonMapper json = JsonMapper.builder().build();
    private final List<JobService> started = new ArrayList<>();

    record Node(JobService jobs, ReviewService review, TemplateService templates, AuditLog audit, UploadStore uploads, FeedStore feeds) {}

    Node node(boolean fourEyes) throws Exception {
        String work = tmp.resolve("work").toString();
        UploadStore uploads = new UploadStore(work, "");
        SourceResolver resolver = new SourceResolver(uploads, new S3Access("", "", false), work);
        ResultStore store = new LocalDirResultStore(tmp.resolve("store"));
        JobRepository repo = new JobRepository(store, json);
        JobService js = new JobService(new LocalDiffRunner(), uploads, resolver, repo, work,
                32, 2, 1_000_000, 200_000, 20, 5, 500, "partitions", 120, 0);
        started.add(js);
        CurrentUser user = new CurrentUser(new SecurityProperties());
        AuditLog audit = new AuditLog(store, json, user);
        new JobAuditListener(audit, js);
        TemplateStore ts = new TemplateStore(store, json);
        ReviewService rs = new ReviewService(store, json, audit, user, ts, js, fourEyes, 0);
        TemplateService tpl = new TemplateService(ts, js, audit, user, json);
        return new Node(js, rs, tpl, audit, uploads, new FeedStore(work, json));
    }

    @AfterEach
    void stop() { started.forEach(j -> { try { var m = JobService.class.getDeclaredMethod("stop"); m.setAccessible(true); m.invoke(j); } catch (Exception ignored) { } }); }

    static ReconJob await(JobService js, String id) throws InterruptedException {
        for (int i = 0; i < 600; i++) {
            ReconJob j = js.get(id);
            if (j.status == ReconJob.Status.DONE) return j;
            if (j.status == ReconJob.Status.FAILED) fail("job failed: " + j.error);
            Thread.sleep(50);
        }
        fail("job did not finish");
        return null;
    }

    private ReconJob demo(Node n, String user) throws Exception {
        ReconSetup s = new DemoData(n.uploads(), n.feeds()).setup();
        return await(n.jobs(), CurrentUser.as(user, () -> n.jobs().submit(s, user)).id);
    }

    private static ReviewService.AnnotationRequest ann(String type, String feed, String key, String driver, String status, String comment) {
        ReviewService.AnnotationRequest r = new ReviewService.AnnotationRequest();
        r.type = type; r.feed = feed; r.key = key; r.driver = driver; r.status = status; r.comment = comment;
        return r;
    }

    @Test
    void annotationsPersistAndDriveUnexplainedCounts() throws Exception {
        Node n1 = node(false);
        ReconJob job = demo(n1, "alice");
        assertEquals("alice", job.runBy);
        long before = ((Number) n1.review().jobReview(job).get("unexplained")).longValue();
        assertEquals(58, before);

        CurrentUser.as("bob", () -> n1.review().annotate(job, ann("DRIVER", "trades", null, "OWN:risk_weight_pct,rwa", "EXPECTED", "RW methodology")));
        CurrentUser.as("bob", () -> n1.review().annotate(job, ann("CAUSE", "securities", "SEC0005", null, "EXPLAINED", "price drop")));
        CurrentUser.as("bob", () -> n1.review().annotate(job, ann("ROW", "trades", "TRD0000060", null, "DEFECT", "should not move")));
        CurrentUser.as("bob", () -> n1.review().annotate(job, ann("ROW", "trades", "TRD0000060", null, "EXPLAINED", "re-org, confirmed")));

        // validation
        assertThrows(IllegalArgumentException.class, () -> n1.review().annotate(job, ann("ROW", "trades", "TRD0000060", null, "EXPECTED", " ")));
        assertThrows(IllegalArgumentException.class, () -> n1.review().annotate(job, ann("ROW", "trades", "TRD0000060", null, "MAYBE", "x")));
        assertThrows(NoSuchElementException.class, () -> n1.review().annotate(job, ann("ROW", "trades", "NOPE", null, "EXPECTED", "x")));

        // a fresh server on the same store sees everything
        Node n2 = node(false);
        ReconJob j2 = n2.jobs().get(job.id);
        assertEquals("alice", j2.runBy);
        List<ReviewEvent> hist = n2.review().annotations(job.id, "trades", "TRD0000060", null, false);
        assertEquals(2, hist.size(), "history is kept");
        assertEquals("EXPLAINED", hist.get(0).status, "newest first");
        assertEquals(1, n2.review().annotations(job.id, "trades", "TRD0000060", null, true).size());

        Map<String, Object> trades = n2.review().counts(j2, "trades", ResultViews.Scope.ALL);
        assertEquals(39L, trades.get("rowsWithIssues"));
        assertEquals(16L, trades.get("EXPECTED"), "16 trades whose only own change is the risk weight");
        assertEquals(9L, trades.get("EXPLAINED"), "7 trades via SEC0005 + TRD0000136 (mixed: SEC0005 and risk weight) + TRD0000060");
        long after = ((Number) n2.review().jobReview(j2).get("unexplained")).longValue();
        assertTrue(after < before);

        // rows carry the effective annotation and where it came from
        ReconGraph g = new ReconGraph(j2, n2.review().snapshot(job.id));
        ResultIndex ix = j2.index("trades");
        assertEquals("ROW", g.effective("trades", ix.byKey("TRD0000060")).via());
        assertEquals("CAUSE", g.effective("trades", ix.byKey("TRD0000136")).via());
        assertEquals("EXPLAINED", g.effective("trades", ix.byKey("TRD0000136")).status(), "mixed: worse of EXPECTED and EXPLAINED");

        // explain: every changed trade of P003 is reviewed, so P003 is explained via its children and nothing is left
        Map<String, Object> ex = g.explain("portfolio", "P003", "rwa");
        @SuppressWarnings("unchecked") Map<String, Object> link = ((List<Map<String, Object>>) ex.get("links")).get(0);
        @SuppressWarnings("unchecked") Map<String, Object> rec = (Map<String, Object>) link.get("reconciliation");
        assertEquals("1033052.58", rec.get("reviewedDelta"));
        assertEquals("0", rec.get("unreviewedDelta"));
        assertEquals("CHILDREN", g.effective("portfolio", j2.index("portfolio").byKey("P003")).via());
        // same number in the summary review (review bar) as in the explain box
        Map<String, Object> pc = n2.review().counts(j2, "portfolio", ResultViews.Scope.ALL);
        @SuppressWarnings("unchecked") Map<String, String> ud = (Map<String, String>) pc.get("unexplainedDeltas");
        Map<String, Object> whole = g.explain("portfolio", null, "rwa");
        @SuppressWarnings("unchecked") Map<String, Object> wrec = (Map<String, Object>) ((List<Map<String, Object>>) whole.get("links")).get(0).get("reconciliation");
        assertEquals(0, new java.math.BigDecimal(ud.get("rwa")).compareTo(new java.math.BigDecimal((String) wrec.get("unreviewedDelta"))),
                ud + " vs " + wrec);

        // audit trail has submit, finish and the annotations
        List<Map<String, Object>> ev = n2.audit().read(job.id, null, 100);
        Set<Object> types = new HashSet<>();
        ev.forEach(e -> types.add(e.get("type")));
        assertTrue(types.containsAll(Set.of("JOB_SUBMITTED", "JOB_FINISHED", "ANNOTATION")), types.toString());
        assertEquals(4, n2.audit().read(job.id, "ANNOTATION", 100).size());
        @SuppressWarnings("unchecked") Map<String, Object> fin = (Map<String, Object>) n2.audit().read(job.id, "JOB_FINISHED", 1).get(0).get("details");
        assertTrue(fin.toString().contains("sha256"));
        assertNotNull(j2.feeds.get("trades").baseline.sha256);
        assertEquals(64, j2.feeds.get("trades").baseline.sha256.length());
    }

    @Test
    void fourEyesSignOffAndLock() throws Exception {
        Node n = node(true);
        ReconJob job = demo(n, "alice");
        ForbiddenException fe = assertThrows(ForbiddenException.class, () -> CurrentUser.as("alice", () -> n.review().signoff(job, "APPROVED", "self")));
        assertTrue(fe.getMessage().contains("Four-eyes"));
        assertThrows(IllegalArgumentException.class, () -> CurrentUser.as("dave", () -> n.review().signoff(job, "REJECTED", "")));
        CurrentUser.as("dave", () -> n.review().signoff(job, "APPROVED", "all explained"));
        assertThrows(ReviewLockedException.class, () -> CurrentUser.as("bob", () -> n.review().annotate(job, ann("FEED", "trades", null, null, "OPEN", null))));
        CurrentUser.as("erin", () -> n.review().signoff(job, "REJECTED", "reopen: one more defect"));
        CurrentUser.as("bob", () -> n.review().annotate(job, ann("FEED", "trades", null, null, "OPEN", null)));

        Node n2 = node(true);
        Map<String, Object> st = CurrentUser.as("alice", () -> n2.review().signoffState(n2.jobs().get(job.id)));
        assertEquals("REJECTED", st.get("state"));
        assertEquals(2, ((List<?>) st.get("history")).size());
        assertEquals(false, st.get("canSignOff"), "alice ran it");
        assertEquals(2, n2.audit().read(job.id, "SIGNOFF", 10).size());
    }

    @Test
    void templateVersionsRunsAndRulesCarryToNextRun() throws Exception {
        Node n = node(false);
        ReconJob first = demo(n, "alice");
        TemplateService.SaveRequest sr = new TemplateService.SaveRequest();
        sr.name = "Basel RWA";
        sr.fromJob = first.id;
        sr.comment = "v1";
        Template t1 = CurrentUser.as("admin", () -> n.templates().save(sr));
        assertEquals(1, t1.version);
        sr.comment = "v2";
        assertEquals(2, CurrentUser.as("admin", () -> n.templates().save(sr)).version);
        assertEquals(List.of(1, 2), n.templates().store().versions("Basel RWA"));

        // run v1 on explicit new sources: the template's inputs for portfolio replaced by B-vs-B (no differences)
        TemplateService.RunRequest rr = new TemplateService.RunRequest();
        rr.version = 1;
        ReconSetup.Feed pf = first.setup.feed("portfolio");
        rr.sources.put("portfolio", Map.of("baseline", pf.testrun, "testrun", pf.testrun));
        ReconJob run = await(n.jobs(), CurrentUser.as("alice", () -> n.templates().run("Basel RWA", rr)).id);
        assertEquals("Basel RWA", run.setup.template);
        assertEquals(1, run.setup.templateVersion);
        assertEquals("MATCH", run.feedStatus("portfolio"));

        // annotation saved as a rule on the template ...
        ReviewService.AnnotationRequest a = ann("DRIVER", "trades", null, "OWN:risk_weight_pct,rwa", "EXPECTED", "RW methodology R-2026.12");
        a.saveAsRule = true;
        CurrentUser.as("carol", () -> n.review().annotate(run, a));
        List<TemplateRule> rules = n.templates().store().rules("Basel RWA");
        assertEquals(1, rules.size());
        assertEquals("carol", rules.get(0).author);

        // ... marks the same driver EXPECTED automatically in the next run
        ReconJob next = await(n.jobs(), CurrentUser.as("alice", () -> n.templates().run("Basel RWA", new TemplateService.RunRequest())).id);
        Map<String, Object> c = n.review().counts(next, "trades", ResultViews.Scope.ALL);
        assertEquals(16L, c.get("EXPECTED"));
        ReviewEvent auto = n.review().annotations(next.id, "trades", null, "DRIVER", true).get(0);
        assertEquals(rules.get(0).id, auto.ruleId);
        assertFalse(n.audit().read(next.id, "RULE_APPLIED", 5).isEmpty());
        assertFalse(n.audit().read(null, "TEMPLATE_SAVED", 5).isEmpty());
    }

    @Test
    void placeholdersInTemplateSources() {
        Template t = new Template();
        t.name = "x";
        t.version = 3;
        t.setup = new ReconSetup();
        ReconSetup.Feed f = new ReconSetup.Feed();
        f.id = "trades";
        f.config = new com.recon.engine.FeedConfig();
        f.config.name = "trades";
        f.baseline = "s3://bucket/{date:yyyyMMdd}/trades_{env}.csv";
        f.testrun = "/nas/{date}/trades.csv";
        t.setup.feeds.add(f);
        TemplateService ts = new TemplateService(null, null, null, null, json);
        TemplateService.RunRequest rr = new TemplateService.RunRequest();
        rr.params = Map.of("date", "2026-12-04", "env", "uat");
        ReconSetup s = ts.prepare(t, rr);
        assertEquals("s3://bucket/20261204/trades_uat.csv", s.feeds.get(0).baseline);
        assertEquals("/nas/2026-12-04/trades.csv", s.feeds.get(0).testrun);
        assertEquals(3, s.templateVersion);
        rr.params = Map.of("date", "2026-12-04");
        assertThrows(IllegalArgumentException.class, () -> ts.prepare(t, rr));
    }
}
