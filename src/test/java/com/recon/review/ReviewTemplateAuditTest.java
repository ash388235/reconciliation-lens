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
                32, 2, 1_000_000, 200_000, 0.25, 20, 5, 0.5, 500, "partitions", 120, 0);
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

    private static ReviewService.AnnotationRequest ann(String type, String feed, String key, String driver, String status, String comment, String ticket) {
        ReviewService.AnnotationRequest r = ann(type, feed, key, driver, status, comment);
        r.ticket = ticket;
        return r;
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
        assertEquals(16, rules.get(0).rows.size(), "the rule keeps the 16 reviewed rows and their values");
        ReviewEvent auto = n.review().annotations(next.id, "trades", "TRD0000133", "ROW", true).get(0);
        assertEquals(rules.get(0).id, auto.ruleId);
        assertEquals("EXPECTED", auto.status);
        assertFalse(n.audit().read(next.id, "RULE_APPLIED", 5).isEmpty());
        assertFalse(n.audit().read(null, "TEMPLATE_SAVED", 5).isEmpty());
    }

    /** Save as template with path patterns per feed: the saved setup carries them as default sources. */
    @Test
    void saveAsTemplateWithPathPatterns() throws Exception {
        Node n = node(false);
        ReconJob first = demo(n, "alice");
        TemplateService.SaveRequest sr = new TemplateService.SaveRequest();
        sr.name = "Nightly";
        sr.fromJob = first.id;
        sr.sources = Map.of("trades", Map.of("baseline", "/nas/{date:yyyyMMdd}/trades_a.txt", "testrun", "s3://risk/{date}/trades_b.txt"));
        Template t = CurrentUser.as("admin", () -> n.templates().save(sr));
        ReconSetup.Feed tr = t.setup.feed("trades");
        assertEquals("/nas/{date:yyyyMMdd}/trades_a.txt", tr.baseline);
        assertEquals("s3://risk/{date}/trades_b.txt", tr.testrun);
        assertEquals(first.setup.feed("portfolio").baseline, t.setup.feed("portfolio").baseline, "feeds without a pattern keep this run's file");
        sr.sources = Map.of("nope", Map.of("baseline", "/x"));
        assertThrows(IllegalArgumentException.class, () -> CurrentUser.as("admin", () -> n.templates().save(sr)));
        sr.sources = Map.of("trades", Map.of("baseline", "/nas/{date/x.txt"));
        assertThrows(IllegalArgumentException.class, () -> CurrentUser.as("admin", () -> n.templates().save(sr)));
    }

    private String upload(Node n, String name, String content) throws Exception {
        return n.uploads().save(new java.io.ByteArrayInputStream(content.getBytes(java.nio.charset.StandardCharsets.UTF_8)), name).id();
    }

    private ReconJob runTpl(Node n, String tpl, String base, String test) throws Exception {
        TemplateService.RunRequest rr = new TemplateService.RunRequest();
        rr.sources.put("pos", Map.of("baseline", upload(n, "base.csv", base), "testrun", upload(n, "test.csv", test)));
        return await(n.jobs(), CurrentUser.as("alice", () -> n.templates().run(tpl, rr)).id);
    }

    /** A rule saved from a review keeps the reviewed values: a different difference next time is left OPEN, not hidden. */
    @Test
    void rulesOnlyExplainTheReviewedDifference() throws Exception {
        Node n = node(false);
        ReconSetup s = new ReconSetup();
        s.name = "positions";
        ReconSetup.Feed f = new ReconSetup.Feed();
        f.id = "pos";
        f.config = new com.recon.engine.FeedConfig();
        f.config.name = "pos";
        f.config.delimiter = ";";
        f.config.keyColumns = new ArrayList<>(List.of("id"));
        f.config.columns.put("qty", com.recon.engine.ColumnRule.of(com.recon.engine.ColumnRule.Type.NUMERIC));
        s.feeds.add(f);
        TemplateService.SaveRequest sr = new TemplateService.SaveRequest();
        sr.name = "Positions";
        sr.setup = s;
        CurrentUser.as("admin", () -> n.templates().save(sr));
        String base = "id;qty\nA1;5\nA2;10\nA3;1\n";

        ReconJob day1 = runTpl(n, "Positions", base, "id;qty\nA1;5\nA2;12\nA3;2\n");
        ReviewService.AnnotationRequest a = ann("ROW", "pos", null, null, "EXPECTED", "lot split, R-2026.12");
        a.keys = List.of("A2", "A3");                                  // multi-row review: one rule per row
        a.saveAsRule = true;
        CurrentUser.as("carol", () -> n.review().annotate(day1, a));
        List<TemplateRule> rules = n.templates().store().rules("Positions");
        assertEquals(2, rules.size());
        assertArrayEquals(new String[]{"10", "12"}, rules.stream().filter(r -> r.target.key.equals("A2")).findFirst().orElseThrow().rows.get("A2").values.get("qty"));

        // same difference: explained by the rules
        ReconJob day2 = runTpl(n, "Positions", base, "id;qty\nA1;5\nA2;12\nA3;2\n");
        assertEquals(0L, n.review().counts(day2, "pos", ResultViews.Scope.ALL).get("unexplained"));

        // qty 10 -> 6006: the rule matches the key but the difference changed -> OPEN with the reason
        ReconJob day3 = runTpl(n, "Positions", base, "id;qty\nA1;5\nA2;6006\nA3;2\n");
        Map<String, Object> c3 = n.review().counts(day3, "pos", ResultViews.Scope.ALL);
        assertEquals(1L, c3.get("unexplained"));
        assertEquals(1L, c3.get("OPEN"));
        ReviewEvent open = n.review().annotations(day3.id, "pos", "A2", null, true).get(0);
        assertEquals("OPEN", open.status);
        assertTrue(open.comment.contains("difference changed") && open.comment.contains("6006"), open.comment);

        // re-reviewed with a band of +-10 on the change: 10 -> 6010 is within it
        ReviewService.AnnotationRequest b = ann("ROW", "pos", "A2", null, "EXPLAINED", "migration: qty restated");
        b.saveAsRule = true;
        b.band = new TemplateRule.Band();
        b.band.abs = 10.0;
        b.expires = java.time.LocalDate.now().plusDays(30).toString();
        CurrentUser.as("carol", () -> n.review().annotate(day3, b));
        assertEquals(2, n.templates().store().rules("Positions").size(), "one rule per target");
        ReconJob day4 = runTpl(n, "Positions", base, "id;qty\nA1;5\nA2;6010\nA3;2\n");
        assertEquals(0L, n.review().counts(day4, "pos", ResultViews.Scope.ALL).get("unexplained"));
        ReconJob day5 = runTpl(n, "Positions", base, "id;qty\nA1;5\nA2;6030\nA3;2\n");
        assertEquals(1L, n.review().counts(day5, "pos", ResultViews.Scope.ALL).get("unexplained"));

        // a new column changing on a reviewed row is a different difference
        ReconJob day6 = runTpl(n, "Positions", "id;qty;desk\nA1;5;x\nA2;10;R\nA3;1;x\n", "id;qty;desk\nA1;5;x\nA2;6010;C\nA3;2;x\n");
        assertTrue(n.review().annotations(day6.id, "pos", "A2", null, true).get(0).comment.contains("desk"));

        // rules added by hand need a band; expired rules are skipped
        ReviewEvent.Target feedT = new ReviewEvent.Target("FEED", "pos", null, null);
        assertThrows(IllegalArgumentException.class, () -> n.review().addRule("Positions", feedT, "EXPECTED", "anything", null, null, null, null, null));
        n.review().addRule("Positions", feedT, "EXPECTED", "small qty moves", null, "qty", -5.0, 5.0, java.time.LocalDate.now().minusDays(1).toString());
        ReconJob day7 = runTpl(n, "Positions", base, "id;qty\nA1;6\nA2;6006\nA3;2\n");
        assertEquals(1L, n.review().counts(day7, "pos", ResultViews.Scope.ALL).get("unexplained"), "expired band rule not applied to A1");
        n.review().addRule("Positions", feedT, "EXPECTED", "small qty moves", null, "qty", -5.0, 5.0, null);
        ReconJob day8 = runTpl(n, "Positions", base, "id;qty\nA1;6\nA2;6006\nA3;2\nA4;100\n");
        Map<String, Object> c8 = n.review().counts(day8, "pos", ResultViews.Scope.ALL);
        assertEquals(1L, c8.get("unexplained"), "A4 (+100, added) is outside the band: " + c8);

        // an approver can save an existing annotation as a rule
        ReviewEvent ann = CurrentUser.as("bob", () -> n.review().annotate(day8, ann("ROW", "pos", "A4", null, "EXPECTED", "new position"))).get(0);
        TemplateRule fromAnn = n.review().ruleFromAnnotation(day8, ann.id, null, null, null);
        assertEquals(ann.id, fromAnn.sourceAnnotation);
        assertEquals("ONLY_B", fromAnn.rows.get("A4").status);
    }

    /** The Excel export is review evidence: numbers as numbers, review columns, root cause, sign-off on the cover. */
    @Test
    void excelExportCarriesReviewAndSignoff() throws Exception {
        Node n = node(false);
        ReconJob job = demo(n, "alice");
        CurrentUser.as("bob", () -> n.review().annotate(job, ann("CAUSE", "collateral", "COL0013", null, "EXPECTED", "ineligible from Dec", "RISK-1")));
        CurrentUser.as("dave", () -> n.review().signoff(job, "APPROVED", "ok"));
        java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
        ExcelExporter.write(job, "trades", ResultViews.Scope.ALL, null, n.review().snapshot(job.id),
                n.review().counts(job, "trades", ResultViews.Scope.ALL), bos);
        try (var wb = new org.apache.poi.xssf.usermodel.XSSFWorkbook(new java.io.ByteArrayInputStream(bos.toByteArray()))) {
            var cover = wb.getSheet("Summary");
            Map<String, String> kv = new HashMap<>();
            for (var row : cover) if (row.getCell(0) != null && row.getCell(1) != null)
                kv.putIfAbsent(row.getCell(0).toString(), row.getCell(1).toString());
            assertEquals("APPROVED", kv.get("Sign-off state"));
            assertEquals("dave", kv.get("Signed off by"));
            assertTrue(kv.containsKey("Sign-off history"));
            var diffs = wb.getSheet("Differences");
            List<String> head = new ArrayList<>();
            diffs.getRow(0).forEach(c -> head.add(c.getStringCellValue()));
            int keyCol = 0, review = head.indexOf("review"), comment = head.indexOf("comment"), ticket = head.indexOf("ticket"),
                    author = head.indexOf("reviewed by"), cause = head.indexOf("root cause / driver"), rwaB = head.indexOf("rwa [B]");
            assertTrue(review > 0 && comment > 0 && ticket > 0 && author > 0 && cause > 0 && rwaB > 0, head.toString());
            boolean found = false;
            for (var row : diffs) {
                if (row.getRowNum() == 0) continue;
                assertEquals(org.apache.poi.ss.usermodel.CellType.NUMERIC, row.getCell(rwaB).getCellType(), "rwa is a number");
                if ("TRD0000041".equals(row.getCell(keyCol).getStringCellValue())) {
                    found = true;
                    assertEquals("EXPECTED", row.getCell(review).getStringCellValue());
                    assertEquals("ineligible from Dec", row.getCell(comment).getStringCellValue());
                    assertEquals("RISK-1", row.getCell(ticket).getStringCellValue());
                    assertEquals("bob", row.getCell(author).getStringCellValue());
                    assertTrue(row.getCell(cause).getStringCellValue().contains("COL0013"));
                }
            }
            assertTrue(found);
            var onlyA = wb.getSheet("Only In Baseline");
            List<String> h2 = new ArrayList<>();
            onlyA.getRow(0).forEach(c -> h2.add(c.getStringCellValue()));
            assertTrue(h2.contains("review") && h2.contains("root cause / driver"));
            assertEquals("UNREVIEWED", onlyA.getRow(1).getCell(h2.indexOf("review")).getStringCellValue());
        }
    }

    /**
     * A compared column missing from the test run is a schema issue: unexplained until reviewed (SCHEMA target), data
     * quality ERRORS, in the export; a review saved as a rule accepts the same schema change in later template runs.
     */
    @Test
    void schemaChangeIsReviewableAndCarriedByRules() throws Exception {
        Node n = node(false);
        ReconSetup s = new ReconSetup();
        s.name = "positions";
        ReconSetup.Feed f = new ReconSetup.Feed();
        f.id = "pos";
        f.config = new com.recon.engine.FeedConfig();
        f.config.name = "pos";
        f.config.delimiter = ";";
        f.config.keyColumns = new ArrayList<>(List.of("id"));
        f.config.columns.put("qty", com.recon.engine.ColumnRule.of(com.recon.engine.ColumnRule.Type.NUMERIC));
        f.config.columns.put("rwa", com.recon.engine.ColumnRule.of(com.recon.engine.ColumnRule.Type.NUMERIC));
        s.feeds.add(f);
        TemplateService.SaveRequest sr = new TemplateService.SaveRequest();
        sr.name = "Schema";
        sr.setup = s;
        CurrentUser.as("admin", () -> n.templates().save(sr));
        String base = "id;qty;rwa\nA1;5;100\nA2;10;200\n";

        ReconJob day1 = runTpl(n, "Schema", base, "id;qty\nA1;5\nA2;10\n");
        assertEquals("DIFF", day1.feedStatus("pos"), "never MATCH when a compared column vanished");
        assertEquals("ERRORS", day1.result("pos").dataQuality());
        assertEquals("CLEAN", day1.result("pos").rowDataQuality());
        Map<String, Object> c1 = n.review().counts(day1, "pos", ResultViews.Scope.ALL);
        assertEquals(1L, c1.get("unexplained"));
        assertEquals(1L, c1.get("schemaUnexplained"));
        assertEquals(1L, c1.get("rowsWithIssues"));
        @SuppressWarnings("unchecked") Map<String, Object> sc = ((List<Map<String, Object>>) c1.get("schema")).get(0);
        assertEquals("rwa", sc.get("column"));
        assertEquals("MISSING_IN_TEST_RUN", sc.get("change"));
        assertThrows(NoSuchElementException.class, () -> CurrentUser.as("carol", () -> n.review().annotate(day1, ann("SCHEMA", "pos", "qty", null, "EXPECTED", "x"))));

        ReviewService.AnnotationRequest a = ann("SCHEMA", "pos", "rwa", null, "EXPECTED", "rwa moved to the capital feed, R-2026.12", "RISK-7");
        a.saveAsRule = true;
        CurrentUser.as("carol", () -> n.review().annotate(day1, a));
        Map<String, Object> c1b = n.review().counts(day1, "pos", ResultViews.Scope.ALL);
        assertEquals(0L, c1b.get("unexplained"));
        java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
        ExcelExporter.write(day1, "pos", ResultViews.Scope.ALL, null, n.review().snapshot(day1.id), c1b, bos);
        try (var wb = new org.apache.poi.xssf.usermodel.XSSFWorkbook(new java.io.ByteArrayInputStream(bos.toByteArray()))) {
            var row = wb.getSheet("Schema Changes").getRow(1);
            assertEquals("rwa", row.getCell(0).getStringCellValue());
            assertEquals("EXPECTED", row.getCell(4).getStringCellValue());
            assertEquals("RISK-7", row.getCell(7).getStringCellValue());
        }

        // next run: the same column missing again is accepted by the rule; the rule never hides another change
        ReconJob day2 = runTpl(n, "Schema", base, "id;qty\nA1;5\nA2;10\n");
        assertEquals(0L, n.review().counts(day2, "pos", ResultViews.Scope.ALL).get("unexplained"));
        ReconJob day3 = runTpl(n, "Schema", base, "id;qty;rwa;floor\nA1;5;100;1\nA2;10;200;1\n");
        Map<String, Object> c3 = n.review().counts(day3, "pos", ResultViews.Scope.ALL);
        assertEquals(0L, c3.get("unexplained"), "a new column is a warning, not an issue, by default");
        assertEquals("WARNINGS", day3.result("pos").dataQuality());
        assertEquals("NEW_IN_TEST_RUN", ((List<Map<String, Object>>) c3.get("schema")).get(0).get("change"));
    }

    /** A portfolio row is explained by its linked trades (never "own change"), in /explain and in the Excel export. */
    @Test
    @SuppressWarnings("unchecked")
    void parentRowsAreExplainedByLinkedRows() throws Exception {
        Node n = node(false);
        ReconJob job = demo(n, "alice");
        ReconGraph g = new ReconGraph(job, n.review().snapshot(job.id));
        Map<String, Object> cause = (Map<String, Object>) g.explain("portfolio", "P003", null).get("cause");
        assertEquals("LINKED_CHANGE", cause.get("kind"), cause.toString());
        assertEquals("LINKED:trades", cause.get("driverId"));
        String label = (String) cause.get("label");
        assertTrue(label.startsWith("Explained by linked basel_trades: ") && label.contains("SEC0005") && label.contains("risk_weight_pct"), label);
        assertEquals(List.of(), cause.get("ownInputColumns"));
        List<Map<String, Object>> ld = (List<Map<String, Object>>) cause.get("linkedDrivers");
        assertEquals("OWN:risk_weight_pct,rwa", ld.get(0).get("driverId"));
        assertNotNull(ld.get(0).get("sharePct"));
        // a trade's own change names its inputs, not the calculated rwa
        assertEquals(List.of("risk_weight_pct"), ((Map<String, Object>) g.explain("trades", "TRD0000133", "rwa").get("cause")).get("ownInputColumns"));

        java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
        ExcelExporter.write(job, "portfolio", ResultViews.Scope.ALL, null, n.review().snapshot(job.id),
                n.review().counts(job, "portfolio", ResultViews.Scope.ALL), bos);
        try (var wb = new org.apache.poi.xssf.usermodel.XSSFWorkbook(new java.io.ByteArrayInputStream(bos.toByteArray()))) {
            var diffs = wb.getSheet("Differences");
            List<String> head = new ArrayList<>();
            diffs.getRow(0).forEach(c -> head.add(c.getStringCellValue()));
            int cc = head.indexOf("root cause / driver"), id = head.indexOf("driver id");
            Map<String, String> byKey = new HashMap<>();
            for (var row : diffs) if (row.getRowNum() > 0) {
                String c = row.getCell(cc).getStringCellValue();
                assertFalse(c.startsWith("Own change"), row.getCell(0) + ": " + c);
                byKey.put(row.getCell(0).getStringCellValue(), c);
                if (c.startsWith("Explained by linked")) assertEquals("LINKED:trades", row.getCell(id).getStringCellValue());
            }
            for (String p : List.of("P001", "P002", "P003")) assertTrue(byKey.get(p).startsWith("Explained by linked basel_trades"), p + ": " + byKey.get(p));
            assertTrue(byKey.get("P001").contains("COL0013"), byKey.get("P001"));
            var causes = wb.getSheet("Causes");
            assertNotNull(causes, "Causes sheet");
            List<String> ch = new ArrayList<>();
            causes.getRow(0).forEach(c -> ch.add(c.getStringCellValue()));
            assertEquals(List.of("scope", "linked dataset", "driver id", "kind", "cause", "rows", "measure", "measure delta", "share of gross change %",
                    "review", "unexplained rows", "rows with issues"), ch);
            boolean whole = false, p3 = false;
            for (var row : causes) {
                if (row.getRowNum() == 0) continue;
                String scope = row.getCell(0).getStringCellValue(), driver = row.getCell(2).getStringCellValue();
                var share = row.getCell(8);
                if (share != null && share.getCellType() == org.apache.poi.ss.usermodel.CellType.NUMERIC)
                    assertTrue(share.getNumericCellValue() >= 0 && share.getNumericCellValue() <= 100, "share of the gross change: " + share);
                if (scope.equals("Whole feed") && driver.equals("REF:collateral/COL0013")) {
                    whole = true;
                    assertEquals(3, (int) row.getCell(5).getNumericCellValue());
                    assertTrue(row.getCell(8).getNumericCellValue() > 50, "COL0013 is most of the RWA change");
                }
                if (scope.endsWith("P003") && driver.equals("OWN:risk_weight_pct,rwa")) p3 = true;
            }
            assertTrue(whole && p3, "whole-feed and per-portfolio causes");
        }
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
