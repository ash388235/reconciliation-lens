package com.recon.review;

import com.recon.audit.AuditLog;
import com.recon.engine.DiffResult;
import com.recon.security.CurrentUser;
import com.recon.security.ForbiddenException;
import com.recon.security.Roles;
import com.recon.service.*;
import com.recon.service.ResultIndex.Entry;
import com.recon.store.NodeIdentity;
import com.recon.store.ResultStore;
import com.recon.template.TemplateRule;
import com.recon.template.TemplateStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

import java.io.*;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Review and sign-off of a reconciliation: annotations on rows, root causes, drivers and feeds (append-only log per
 * job in the result store: {@code <jobId>/review/<node>.jsonl}), effective status of every row, counts of what is
 * still unexplained, job sign-off (optionally four-eyes) and template rules applied to new runs.
 */
@Service
public class ReviewService implements JobService.JobListener {
    private static final Logger log = LoggerFactory.getLogger(ReviewService.class);
    static final String DIR = "review/";

    private final ResultStore store;
    private final JsonMapper json;
    private final AuditLog audit;
    private final CurrentUser user;
    private final TemplateStore templates;
    private final boolean fourEyes;
    private final long cacheMillis;
    private final Map<String, Cached> cache = new ConcurrentHashMap<>();

    private record Cached(ReviewSnapshot snapshot, long at) {}

    public ReviewService(ResultStore store, JsonMapper json, AuditLog audit, CurrentUser user, TemplateStore templates,
                         JobService jobs,
                         @Value("${recon.signoff.four-eyes:false}") boolean fourEyes,
                         @Value("${recon.review.cache-seconds:5}") long cacheSeconds) {
        this.store = store;
        this.json = json.rebuild().disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES).build();
        this.audit = audit;
        this.user = user;
        this.templates = templates;
        this.fourEyes = fourEyes;
        this.cacheMillis = Math.max(0, cacheSeconds) * 1000;
        jobs.addListener(this);
    }

    public boolean fourEyes() { return fourEyes; }

    // ------------------------------------------------------------------ log
    /** Current review state of a job (cached briefly; other servers' entries show up within recon.review.cache-seconds). */
    public ReviewSnapshot snapshot(String jobId) {
        Cached c = cache.get(jobId);
        if (c != null && System.currentTimeMillis() - c.at() < cacheMillis) return c.snapshot();
        ReviewSnapshot s = new ReviewSnapshot(read(jobId));
        cache.put(jobId, new Cached(s, System.currentTimeMillis()));
        return s;
    }

    private List<ReviewEvent> read(String jobId) {
        List<ReviewEvent> out = new ArrayList<>();
        try {
            for (String f : store.list(jobId, DIR)) {
                if (!f.endsWith(".jsonl")) continue;
                try (InputStream in = store.open(jobId, f);
                     BufferedReader r = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = r.readLine()) != null)
                        if (!line.isBlank()) {
                            try { out.add(json.readValue(line, ReviewEvent.class)); }
                            catch (Exception e) { log.debug("Bad review line in {}/{}", jobId, f); }
                        }
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException("Could not read review log of " + jobId + ": " + e.getMessage(), e);
        }
        out.sort(Comparator.comparing((ReviewEvent e) -> e.at == null ? "" : e.at).thenComparing(e -> e.id == null ? "" : e.id));
        return out;
    }

    private synchronized void append(String jobId, List<ReviewEvent> events) {
        if (events.isEmpty()) return;
        StringBuilder sb = new StringBuilder();
        for (ReviewEvent e : events) sb.append(json.writeValueAsString(e)).append('\n');
        try {
            store.append(jobId, DIR + NodeIdentity.NAME + ".jsonl", sb.toString().getBytes(StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new UncheckedIOException("Could not save review of " + jobId + ": " + e.getMessage(), e);
        }
        cache.remove(jobId);
    }

    private static String newId() { return UUID.randomUUID().toString().substring(0, 12); }

    // ------------------------------------------------------------------ annotations
    /** Body of POST /api/jobs/{id}/annotations. Either target or the flat fields (type/feed/key/keys/driver). */
    public static class AnnotationRequest {
        public ReviewEvent.Target target;
        public String type;
        public String feed;
        public String key;
        /** Several rows at once (type ROW): one annotation per key. */
        public List<String> keys;
        public String driver;
        public String status;
        public String comment;
        public String ticket;
        /** Also save as an explanation rule on a template (default: the job's template). Needs APPROVER or ADMIN. */
        public boolean saveAsRule;
        public String template;
        /** Rule only: tolerance around the reviewed change (null = the same values exactly). */
        public TemplateRule.Band band;
        /** Rule only: last day the rule applies (yyyy-MM-dd). */
        public String expires;
    }

    public List<ReviewEvent> annotate(ReconJob job, AnnotationRequest req) {
        if (job.status != ReconJob.Status.DONE) throw new IllegalStateException("Reconciliation is " + job.status);
        ReviewSnapshot snap = snapshot(job.id);
        if (snap.approved())
            throw new ReviewLockedException("Reconciliation " + job.id + " is approved and locked; an approver must reject it before it can be annotated again");
        String status = req.status == null ? null : req.status.trim().toUpperCase(Locale.ROOT);
        if (!ReviewSnapshot.STATUSES.contains(status))
            throw new IllegalArgumentException("status must be one of " + ReviewSnapshot.STATUSES);
        if (!"OPEN".equals(status) && (req.comment == null || req.comment.isBlank()))
            throw new IllegalArgumentException("A comment is required (why is it " + status.toLowerCase(Locale.ROOT) + "?)");
        List<ReviewEvent.Target> targets = targets(req);
        for (ReviewEvent.Target t : targets) check(job, t);
        if (req.saveAsRule) {
            if (!user.has(Roles.APPROVER) && !user.has(Roles.ADMIN))
                throw new ForbiddenException("Saving an annotation as a rule needs role APPROVER or ADMIN");
        }
        String who = user.name();
        String now = Instant.now().toString();
        List<ReviewEvent> out = new ArrayList<>();
        for (ReviewEvent.Target t : targets) {
            ReviewEvent e = new ReviewEvent();
            e.id = newId();
            e.kind = ReviewEvent.ANNOTATION;
            e.jobId = job.id;
            e.at = now;
            e.author = who;
            e.target = t;
            e.status = status;
            e.comment = clip(req.comment, 4000);
            e.ticket = clip(req.ticket, 200);
            out.add(e);
        }
        append(job.id, out);
        for (ReviewEvent e : out) audit.record("ANNOTATION", job.id, who, annotationAudit(e));
        if (req.saveAsRule) {
            String tpl = req.template != null && !req.template.isBlank() ? req.template : job.setup.template;
            if (tpl == null) throw new IllegalArgumentException("This reconciliation was not started from a template: give template to save the rule on");
            for (ReviewEvent e : out) ruleFromAnnotation(job, e, tpl, req.band, req.expires);
        }
        return out;
    }

    /**
     * Saves an annotation of a job as a template rule, keeping the reviewed values of the rows it covers (so a later
     * run only gets the status when the difference is the same, or within the band). Role APPROVER or ADMIN.
     */
    public TemplateRule ruleFromAnnotation(ReconJob job, String annotationId, String template, TemplateRule.Band band, String expires) {
        ReviewEvent e = snapshot(job.id).events().stream().filter(x -> annotationId.equals(x.id) && ReviewEvent.ANNOTATION.equals(x.kind))
                .findFirst().orElseThrow(() -> new NoSuchElementException("No annotation " + annotationId + " in " + job.id));
        String tpl = template != null && !template.isBlank() ? template : job.setup.template;
        if (tpl == null) throw new IllegalArgumentException("This reconciliation was not started from a template: give template to save the rule on");
        return ruleFromAnnotation(job, e, tpl, band, expires);
    }

    private TemplateRule ruleFromAnnotation(ReconJob job, ReviewEvent e, String tpl, TemplateRule.Band band, String expires) {
        if (!user.has(Roles.APPROVER) && !user.has(Roles.ADMIN))
            throw new ForbiddenException("Saving an annotation as a rule needs role APPROVER or ADMIN");
        TemplateRule r = new TemplateRule();
        r.target = new ReviewEvent.Target(e.target.type, e.target.feed, e.target.key, e.target.driver);
        r.status = e.status;
        r.comment = e.comment;
        r.ticket = e.ticket;
        r.sourceJob = job.id;
        r.sourceAnnotation = e.id;
        r.rows = RuleValues.capture(job, r.target);
        r.band = RuleValues.band(band);
        r.expires = RuleValues.date(expires);
        return saveRule(tpl, r);
    }

    private static String clip(String s, int max) { return s == null ? null : s.length() > max ? s.substring(0, max) : s; }

    private static Map<String, Object> annotationAudit(ReviewEvent e) {
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("annotationId", e.id);
        d.put("target", e.target);
        d.put("status", e.status);
        d.put("comment", e.comment);
        if (e.ticket != null) d.put("ticket", e.ticket);
        if (e.ruleId != null) d.put("ruleId", e.ruleId);
        return d;
    }

    static List<ReviewEvent.Target> targets(AnnotationRequest r) {
        List<ReviewEvent.Target> out = new ArrayList<>();
        if (r.target != null) {
            out.add(normalise(r.target));
            return out;
        }
        if (r.keys != null && !r.keys.isEmpty()) {
            if (r.keys.size() > 10_000) throw new IllegalArgumentException("At most 10000 keys per request");
            for (String k : new LinkedHashSet<>(r.keys))
                out.add(normalise(new ReviewEvent.Target(r.type == null ? "ROW" : r.type, r.feed, k, null)));
            return out;
        }
        String type = r.type != null ? r.type : r.driver != null ? "DRIVER" : r.key != null ? "ROW" : "FEED";
        out.add(normalise(new ReviewEvent.Target(type, r.feed, r.key, r.driver)));
        return out;
    }

    private static ReviewEvent.Target normalise(ReviewEvent.Target t) {
        if (t.type == null) t.type = t.driver != null ? "DRIVER" : t.key != null ? "ROW" : "FEED";
        t.type = t.type.trim().toUpperCase(Locale.ROOT);
        if (!List.of("ROW", "CAUSE", "DRIVER", "FEED", "WARNING", "SCHEMA").contains(t.type))
            throw new IllegalArgumentException("target type must be ROW, CAUSE, DRIVER, FEED, WARNING or SCHEMA");
        if (t.feed == null || t.feed.isBlank()) throw new IllegalArgumentException("feed is required");
        switch (t.type) {
            case "ROW", "CAUSE" -> {
                if (t.key == null || t.key.isEmpty()) throw new IllegalArgumentException(t.type + " annotation needs key (rawKey)");
                t.driver = null;
            }
            case "WARNING" -> {
                if (t.key == null || t.key.isEmpty() || t.driver == null || !t.driver.startsWith("STALE:"))
                    throw new IllegalArgumentException("WARNING annotation needs key (rawKey of the reference row) and driver (warningId, e.g. STALE:trades__collateral)");
            }
            case "SCHEMA" -> {
                if (t.key == null || t.key.isBlank()) throw new IllegalArgumentException("SCHEMA annotation needs key (the column name)");
                t.driver = null;
            }
            case "DRIVER" -> {
                if (t.driver == null || t.driver.isBlank()) throw new IllegalArgumentException("DRIVER annotation needs driver (driverId from /explain)");
                t.key = null;
            }
            default -> { t.key = null; t.driver = null; }
        }
        return t;
    }

    private static void check(ReconJob job, ReviewEvent.Target t) {
        if (job.setup.feed(t.feed) == null) throw new NoSuchElementException("No feed " + t.feed + " in this reconciliation");
        if (t.type.equals("SCHEMA")) {
            DiffResult r = job.result(t.feed);
            if (r == null || (!r.columnsOnlyInA.contains(t.key) && !r.columnsOnlyInB.contains(t.key)))
                throw new NoSuchElementException("Column " + t.key + " of " + t.feed + " is not a schema change (it is not missing from or new in the test run)");
            return;
        }
        if (t.type.equals("ROW") || t.type.equals("CAUSE") || t.type.equals("WARNING")) {
            DiffResult r = job.result(t.feed);
            ResultIndex ix = job.index(t.feed);
            if (ix.byKey(t.key) == null) {
                job.ensure(t.feed, r.keyColumns, List.of(t.key));
                ix = job.index(t.feed);
            }
            if (ix.byKey(t.key) == null)
                throw new NoSuchElementException("No row " + ResultViews.display(t.key) + " in " + t.feed + " (rawKey: values joined by U+001F)");
        }
    }

    /** Annotations of a job, newest first; filtered by feed / key / target type; current=true: latest per target only. */
    public List<ReviewEvent> annotations(String jobId, String feed, String key, String type, boolean current) {
        List<ReviewEvent> all = new ArrayList<>(snapshot(jobId).events());
        Collections.reverse(all);
        List<ReviewEvent> out = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (ReviewEvent e : all) {
            if (!ReviewEvent.ANNOTATION.equals(e.kind) || e.target == null) continue;
            if (feed != null && !feed.equals(e.target.feed)) continue;
            if (key != null && !key.equals(e.target.key)) continue;
            if (type != null && !type.equalsIgnoreCase(e.target.type)) continue;
            if (current && !seen.add(e.target.id())) continue;
            out.add(e);
        }
        return out;
    }

    // ------------------------------------------------------------------ effective status and counts
    /** Annotation JSON per row for /rows (null for rows without a review status). */
    public java.util.function.Function<Entry, Map<String, Object>> rowAnnotations(ReconJob job, String feed) {
        ReviewSnapshot s = snapshot(job.id);
        if (s.isEmpty()) return e -> null;
        ReconGraph g = new ReconGraph(job, s);
        return e -> {
            ReviewSnapshot.Effective ef = g.effective(feed, e);
            return ef == null ? null : ef.json();
        };
    }

    /**
     * Review counts over the rows with issues in a scope: by status (EXPECTED, EXPLAINED, DEFECT, OPEN, UNREVIEWED),
     * rowsWithIssues, explained, unexplained (issues without EXPECTED/EXPLAINED) and unexplainedDeltas (sum of
     * test-run minus baseline of numeric columns over unexplained rows).
     */
    public Map<String, Object> counts(ReconJob job, String feed, ResultViews.Scope sc) {
        ReviewSnapshot s = snapshot(job.id);
        ResultIndex ix = job.index(feed);
        if (ix == null) return null;
        DiffResult r = ix.result();
        List<Entry> rows = ResultViews.rows(ix, sc).stream().filter(Entry::hasIssue).toList();
        ReconGraph g = new ReconGraph(job, s);
        if (s.needsDrivers()) g.prefetch(feed, rows.stream().filter(e -> e.kind() == ResultIndex.Kind.DIFF).toList(), new HashSet<>(Set.of(feed)), 0);
        ReviewSnapshot.Counter c = new ReviewSnapshot.Counter();
        Map<String, BigDecimal> un = new LinkedHashMap<>();
        for (Entry e : rows) {
            // same definition as /explain's reconciliation: the change minus what reviewed rows below explain
            ReconGraph.RowReview rr = g.rowReview(feed, e);
            c.add(rr.effective());
            rr.unexplained().forEach((col, d) -> un.merge(col, d, BigDecimal::add));
        }
        // rows the engine counted but did not keep (memory cap): they cannot be reviewed row by row, so they are
        // unexplained unless a review of the whole feed (FEED) covers them; their change is the exact total change
        // minus the change of the kept rows
        ResultViews.NotKept nk = ResultViews.notKept(ix, sc, rows);
        ReviewEvent fa0 = s.feed(feed);
        ReviewSnapshot.Effective feedEf = fa0 == null ? null : new ReviewSnapshot.Effective(fa0.status, "FEED", fa0);
        boolean nkExplained = feedEf != null && feedEf.explained();
        if (nk.rows() > 0) {
            c.add(feedEf, nk.rows());
            if (!nkExplained) nk.deltas().forEach((col, d) -> un.merge(col, d, BigDecimal::add));
        }
        un.values().removeIf(v -> v.signum() == 0);
        // schema changes of the whole feed: a compared column missing from the test run is an issue to review
        List<Map<String, Object>> schema = new ArrayList<>();
        long schemaIssues = 0, schemaUnexplained = 0;
        if (sc.all()) {
            for (SchemaIssue si : schemaIssues(job, feed)) {
                ReviewSnapshot.Effective ef = s.schema(feed, si.column());
                Map<String, Object> x = new LinkedHashMap<>();
                x.put("column", si.column());
                x.put("change", si.change());
                x.put("severity", si.counted() ? "ERROR" : "WARNING");
                x.put("counted", si.counted());
                x.put("explained", ef != null && ef.explained());
                x.put("annotation", ef == null ? null : ef.json());
                schema.add(x);
                if (si.counted()) {
                    c.add(ef);
                    schemaIssues++;
                    if (ef == null || !ef.explained()) schemaUnexplained++;
                }
            }
        }
        Map<String, Object> m = c.json();
        m.put("schema", schema);
        m.put("schemaIssues", schemaIssues);
        m.put("schemaUnexplained", schemaUnexplained);
        Map<String, String> ud = new LinkedHashMap<>();
        un.forEach((k, v) -> ud.put(k, com.recon.engine.CellComparer.plain(v)));
        m.put("unexplainedDeltas", ud);
        m.put("truncated", nk.rows() > 0 || sc.all() && (r.diffRowsTruncated || r.onlyATruncated || r.onlyBTruncated));
        // exact counts with rows not kept: rowsWithIssues above includes them; these say how many and whether a
        // whole-feed review covers them (the only review that can)
        m.put("rowsKept", (long) rows.size());
        m.put("rowsNotKept", nk.rows());
        m.put("notKeptUnexplained", nkExplained ? 0L : nk.rows());
        m.put("notKeptCoveredBy", nk.rows() > 0 && feedEf != null ? "FEED" : null);
        Map<String, String> nkd = new LinkedHashMap<>();
        if (nk.rows() > 0) nk.deltas().forEach((k, v) -> nkd.put(k, com.recon.engine.CellComparer.plain(v)));
        m.put("notKeptDeltas", nkd);
        ReviewEvent fa = s.feed(feed);
        m.put("feedAnnotation", fa == null ? null : new ReviewSnapshot.Effective(fa.status, "FEED", fa).json());
        return m;
    }

    /**
     * A schema change of a feed: change MISSING_IN_TEST_RUN (a compared baseline column the test run lacks: always an
     * issue) or NEW_IN_TEST_RUN (an issue only when the feed's newColumns is ERROR; else a warning).
     */
    public record SchemaIssue(String column, String change, boolean counted) {}

    public static List<SchemaIssue> schemaIssues(ReconJob job, String feed) {
        DiffResult r = job.result(feed);
        List<SchemaIssue> out = new ArrayList<>();
        if (r == null) return out;
        ReconSetup.Feed f = job.setup.feed(feed);
        boolean newCounted = f != null && f.newColumnsAreIssues();
        for (String c : r.columnsOnlyInA) out.add(new SchemaIssue(c, "MISSING_IN_TEST_RUN", true));
        for (String c : r.columnsOnlyInB) out.add(new SchemaIssue(c, "NEW_IN_TEST_RUN", newCounted));
        return out;
    }

    /** Whole-job review state: per feed counts (feeds diffed up front or already drilled into), totals, sign-off. */
    public Map<String, Object> jobReview(ReconJob job) {
        Map<String, Object> m = new LinkedHashMap<>();
        Map<String, Object> feeds = new LinkedHashMap<>();
        long un = 0, issues = 0, schemaUn = 0, schemaIs = 0, defects = 0, notKept = 0, notKeptUn = 0;
        for (ReconSetup.Feed f : job.setup.feeds) {
            if (job.result(f.id) == null) continue;
            Map<String, Object> c = counts(job, f.id, ResultViews.Scope.ALL);
            feeds.put(f.id, c);
            un += ((Number) c.get("unexplained")).longValue();
            issues += ((Number) c.get("rowsWithIssues")).longValue();
            schemaUn += ((Number) c.get("schemaUnexplained")).longValue();
            schemaIs += ((Number) c.get("schemaIssues")).longValue();
            defects += ((Number) c.get("DEFECT")).longValue();
            notKept += ((Number) c.get("rowsNotKept")).longValue();
            notKeptUn += ((Number) c.get("notKeptUnexplained")).longValue();
        }
        m.put("rowsWithIssues", issues);
        m.put("unexplained", un);
        m.put("schemaIssues", schemaIs);
        m.put("schemaUnexplained", schemaUn);
        m.put("defects", defects);
        m.put("rowsNotKept", notKept);
        m.put("notKeptUnexplained", notKeptUn);
        m.put("feeds", feeds);
        m.put("signoff", signoffSummary(job));
        return m;
    }

    // ------------------------------------------------------------------ sign-off
    public ReviewEvent signoff(ReconJob job, String decision, String comment) {
        if (job.status != ReconJob.Status.DONE) throw new IllegalStateException("Reconciliation is " + job.status + "; only finished runs can be signed off");
        String d = decision == null ? "" : decision.trim().toUpperCase(Locale.ROOT);
        if (!d.equals("APPROVED") && !d.equals("REJECTED")) throw new IllegalArgumentException("decision must be APPROVED or REJECTED");
        if (d.equals("REJECTED") && (comment == null || comment.isBlank())) throw new IllegalArgumentException("A comment is required to reject");
        String who = user.name();
        if (fourEyes && job.ranBy(who))
            throw new ForbiddenException("Four-eyes check: " + who + " ran this reconciliation and cannot sign it off");
        ReviewEvent e = new ReviewEvent();
        e.id = newId();
        e.kind = ReviewEvent.SIGNOFF;
        e.jobId = job.id;
        e.at = Instant.now().toString();
        e.author = who;
        e.decision = d;
        e.comment = clip(comment, 4000);
        append(job.id, List.of(e));
        Map<String, Object> det = new LinkedHashMap<>();
        det.put("decision", d);
        det.put("comment", e.comment);
        det.put("runBy", job.runBy);
        Map<String, Object> rv = jobReview(job);
        det.put("unexplained", rv.get("unexplained"));
        if (((Number) rv.get("rowsNotKept")).longValue() > 0) {
            det.put("rowsNotKept", rv.get("rowsNotKept"));
            det.put("notKeptUnexplained", rv.get("notKeptUnexplained"));
        }
        audit.record("SIGNOFF", job.id, who, det);
        return e;
    }

    public Map<String, Object> signoffSummary(ReconJob job) {
        ReviewEvent s = snapshot(job.id).signoff();
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("state", s == null ? "PENDING" : s.decision);
        m.put("by", s == null ? null : s.author);
        m.put("at", s == null ? null : s.at);
        m.put("comment", s == null ? null : s.comment);
        return m;
    }

    public Map<String, Object> signoffState(ReconJob job) {
        ReviewSnapshot snap = snapshot(job.id);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("jobId", job.id);
        m.put("state", snap.signoff() == null ? "PENDING" : snap.signoff().decision);
        m.put("current", snap.signoff());
        List<ReviewEvent> h = new ArrayList<>(snap.events().stream().filter(e -> ReviewEvent.SIGNOFF.equals(e.kind)).toList());
        Collections.reverse(h);
        m.put("history", h);
        m.put("runBy", job.runBy);
        m.put("fourEyes", fourEyes);
        String who = user.name();
        boolean role = user.has(Roles.APPROVER);
        boolean eyes = !fourEyes || !job.ranBy(who);
        m.put("canSignOff", role && eyes && job.status == ReconJob.Status.DONE);
        m.put("reason", !role ? "needs role APPROVER" : !eyes ? "four-eyes: you ran this reconciliation" : null);
        m.put("locked", snap.approved());
        return m;
    }

    // ------------------------------------------------------------------ template rules
    /**
     * A rule added by hand on the template page (no reviewed values): it needs a per-row band on a measure
     * (measure + minDelta and/or maxDelta); rows outside the band are annotated OPEN.
     */
    public TemplateRule addRule(String template, ReviewEvent.Target target, String status, String comment, String ticket,
                                String measure, Double minDelta, Double maxDelta, String expires) {
        if (measure == null || measure.isBlank() || (minDelta == null && maxDelta == null))
            throw new IllegalArgumentException("A rule added by hand needs a per-row band on a measure (measure, minDelta and/or maxDelta), "
                    + "so that a new, bigger difference is not hidden. To keep the exact reviewed values instead, save the rule from a review.");
        if (minDelta != null && maxDelta != null && minDelta > maxDelta) throw new IllegalArgumentException("minDelta must not exceed maxDelta");
        TemplateRule r = new TemplateRule();
        r.target = target;
        r.status = status;
        r.comment = comment;
        r.ticket = ticket;
        r.measure = measure.trim();
        r.minDelta = minDelta;
        r.maxDelta = maxDelta;
        r.expires = RuleValues.date(expires);
        return saveRule(template, r);
    }

    private TemplateRule saveRule(String template, TemplateRule r) {
        try {
            templates.versions(template).stream().findAny()
                    .orElseThrow(() -> new NoSuchElementException("No template " + template));
            r.id = newId();
            r.target = normalise(r.target);
            r.status = r.status == null ? "EXPECTED" : r.status.toUpperCase(Locale.ROOT);
            if (!ReviewSnapshot.STATUSES.contains(r.status)) throw new IllegalArgumentException("status must be one of " + ReviewSnapshot.STATUSES);
            if (r.comment == null || r.comment.isBlank()) throw new IllegalArgumentException("A rule needs a comment");
            r.comment = clip(r.comment, 4000);
            r.ticket = clip(r.ticket, 200);
            r.author = user.name();
            r.created = Instant.now().toString();
            synchronized (templates) {
                List<TemplateRule> rules = templates.rules(template);
                rules.removeIf(x -> x.target != null && x.target.id().equals(r.target.id()));   // one rule per target
                rules.add(r);
                templates.saveRules(template, rules);
            }
            Map<String, Object> d = new LinkedHashMap<>();
            d.put("template", template);
            d.put("rule", r);
            audit.record("RULE_SAVED", r.sourceJob, r.author, d);
            return r;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /**
     * Runs before a job is marked DONE: applies the template's rules (author "rule:<id>"). A rule gives its status only
     * to rows whose difference is the reviewed one (or within its band); a row whose difference changed is annotated
     * OPEN with the reason, so a new defect is never hidden by an old rule.
     */
    @Override
    public void beforeDone(ReconJob job) {
        String tpl = job.setup.template;
        if (tpl == null) return;
        List<TemplateRule> rules;
        try {
            rules = templates.rules(tpl);
        } catch (IOException e) {
            job.progress("Warning: could not read rules of template " + tpl + ": " + e.getMessage());
            return;
        }
        if (rules.isEmpty()) return;
        String now = Instant.now().toString();
        List<ReviewEvent> out = new ArrayList<>();
        int applied = 0, changed = 0, expired = 0;
        Set<String> used = new LinkedHashSet<>();
        // per target: a rule whose reviewed difference matches wins over one that does not; then the most specific rule
        record Pick(TemplateRule rule, RuleValues.Outcome outcome, int rank) {}
        Map<String, Pick> picks = new LinkedHashMap<>();
        for (TemplateRule r : rules) {
            ReviewEvent.Target t = r.target;
            if (t == null || job.setup.feed(t.feed) == null || job.result(t.feed) == null) continue;
            if (RuleValues.expired(r)) { expired++; continue; }
            int specificity = switch (t.type) { case "ROW", "CAUSE", "WARNING", "SCHEMA" -> 2; case "DRIVER" -> 1; default -> 0; };
            for (RuleValues.Outcome o : RuleValues.apply(job, r)) {
                int rank = (o.mismatch() == null ? 10 : 0) + specificity;
                Pick p = picks.get(o.target().id());
                if (p == null || rank > p.rank()) picks.put(o.target().id(), new Pick(r, o, rank));
            }
        }
        for (Pick p : picks.values()) {
            TemplateRule r = p.rule();
            RuleValues.Outcome o = p.outcome();
            ReviewEvent e = new ReviewEvent();
            e.id = newId();
            e.kind = ReviewEvent.ANNOTATION;
            e.jobId = job.id;
            e.at = now;
            e.author = "rule:" + r.id;
            e.target = o.target();
            e.ruleId = r.id;
            e.template = tpl;
            e.ticket = r.ticket;
            if (o.mismatch() == null) {
                e.status = r.status;
                e.comment = r.comment;
                applied++;
            } else {
                e.status = "OPEN";
                e.comment = "Rule matched but the difference changed: " + o.mismatch() + ". Not applied (rule: "
                        + r.status + " \u2013 " + r.comment + ")";
                changed++;
            }
            used.add(r.id);
            out.add(e);
        }
        append(job.id, out);
        if (!out.isEmpty() || expired > 0) {
            job.progress("Template rules of " + tpl + ": " + applied + " row(s) annotated, " + changed
                    + " left OPEN because the difference changed" + (expired > 0 ? ", " + expired + " expired rule(s) skipped" : ""));
            Map<String, Object> d = new LinkedHashMap<>();
            d.put("template", tpl);
            d.put("applied", new ArrayList<>(used));
            d.put("rowsApplied", applied);
            d.put("rowsDifferenceChanged", changed);
            d.put("expired", expired);
            audit.record("RULE_APPLIED", job.id, "system", d);
        }
    }
}
