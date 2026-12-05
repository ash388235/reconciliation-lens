package com.recon.web;

import com.recon.engine.DiffResult;
import com.recon.engine.FeedConfig;
import com.recon.audit.AuditLog;
import com.recon.review.ReviewEvent;
import com.recon.review.ReviewService;
import com.recon.security.CurrentUser;
import com.recon.service.*;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

import java.io.IOException;
import java.util.*;
import java.util.NoSuchElementException;

@RestController
@RequestMapping("/api")
public class ApiController {
    private final UploadStore uploads;
    private final FeedStore feeds;
    private final JobService jobs;
    private final DemoData demo;
    private final SourceResolver sources;
    private final SourceLookup lookup;
    private final ReviewService review;
    private final AuditLog audit;
    private final CurrentUser user;
    private final JobJson jobJson;

    public ApiController(UploadStore uploads, FeedStore feeds, JobService jobs, DemoData demo,
                         SourceResolver sources, SourceLookup lookup, ReviewService review, AuditLog audit,
                         CurrentUser user, JobJson jobJson) {
        this.uploads = uploads;
        this.feeds = feeds;
        this.jobs = jobs;
        this.demo = demo;
        this.sources = sources;
        this.lookup = lookup;
        this.review = review;
        this.audit = audit;
        this.user = user;
        this.jobJson = jobJson;
    }

    // ------------------------------------------------------------------ files
    @PostMapping(value = "/uploads", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public UploadStore.Preview upload(@RequestParam("file") MultipartFile file,
                                      @RequestParam(required = false) String delimiter,
                                      @RequestParam(required = false) String sheet) throws IOException {
        UploadStore.Upload u = uploads.save(file);
        return uploads.preview(u.id(), delimiter, sheet, 20);
    }

    /**
     * Register a file that already sits on the server or a NAS (under recon.input-root), or an S3 object
     * ("s3://bucket/key"), for feeds too big to upload.
     */
    @PostMapping("/uploads/server-file")
    public UploadStore.Preview serverFile(@RequestBody Map<String, String> body) throws IOException {
        String path = body.get("path");
        if (path == null || path.isBlank()) throw new IllegalArgumentException("path is required");
        UploadStore.Upload u;
        if (SourceResolver.isS3(path)) {
            SourceResolver.Source src = sources.resolve(path);
            u = uploads.register(src.path(), src.fileName(), src.location());
        } else u = uploads.register(path);
        return uploads.preview(u.id(), body.get("delimiter"), body.get("sheet"), 20);
    }

    @GetMapping("/uploads/{id}/preview")
    public UploadStore.Preview preview(@PathVariable String id, @RequestParam(required = false) String delimiter,
                                       @RequestParam(required = false) String sheet) throws IOException {
        return uploads.preview(id, delimiter, sheet, 20);
    }

    // ------------------------------------------------------------------ saved feeds
    @GetMapping("/feeds")
    public List<FeedConfig> feeds() throws IOException { return feeds.list(); }

    @PostMapping("/feeds")
    public FeedConfig saveFeed(@RequestBody FeedConfig cfg) {
        FeedConfig saved = feeds.save(cfg);
        audit.record("FEED_SAVED", null, Map.of("feed", saved));
        return saved;
    }

    @DeleteMapping("/feeds/{name}")
    public void deleteFeed(@PathVariable String name) throws IOException {
        feeds.delete(name);
        audit.record("FEED_DELETED", null, Map.of("feed", name));
    }

    // ------------------------------------------------------------------ reconciliations
    @PostMapping("/jobs")
    public Map<String, Object> run(@RequestBody ReconSetup setup) {
        setup.template = null;              // only template runs (POST /api/templates/{name}/run) carry a template
        setup.templateVersion = null;
        return jobInfo(jobs.submit(setup, user.name()), false);
    }

    @PostMapping("/demo")
    public Map<String, Object> demo() throws IOException {
        return jobInfo(jobs.submit(demo.setup(), user.name()), false);
    }

    /** Jobs newest first. withSignoff=true adds each finished job's sign-off state (reads each job's review log). */
    @GetMapping("/jobs")
    public List<Map<String, Object>> list(@RequestParam(defaultValue = "false") boolean withSignoff) {
        return jobs.list().stream().map(j -> jobJson.map(j, false, withSignoff)).toList();
    }

    @GetMapping("/jobs/{id}")
    public Map<String, Object> job(@PathVariable String id) {
        return jobInfo(jobs.get(id), true);
    }

    /**
     * Cancel a queued or running reconciliation (ANALYST: own jobs; ADMIN: any). It ends as CANCELLED; a running diff
     * stops at its next step.
     */
    @PostMapping("/jobs/{id}/cancel")
    public Map<String, Object> cancelJob(@PathVariable String id) {
        ReconJob j = jobs.cancel(id, user.name(), user.has(com.recon.security.Roles.ADMIN));
        audit.record("JOB_CANCELLED", id, Map.of("name", String.valueOf(j.setup.name), "runBy", String.valueOf(j.runBy),
                "status", j.status.name()));
        return jobInfo(j, false);
    }

    /** Run the setup of a finished, failed, interrupted or cancelled reconciliation again, as a new job. */
    @PostMapping("/jobs/{id}/rerun")
    public Map<String, Object> rerunJob(@PathVariable String id) {
        return jobInfo(jobs.rerun(id, user.name()), false);
    }

    /** Delete a finished reconciliation from memory and from the result store. */
    @DeleteMapping("/jobs/{id}")
    public Map<String, Object> deleteJob(@PathVariable String id) throws IOException {
        ReconJob j = jobs.get(id);
        jobs.delete(id);
        audit.record("JOB_DELETED", id, Map.of("name", String.valueOf(j.setup.name), "runBy", String.valueOf(j.runBy)));
        return Map.of("deleted", id);
    }

    /**
     * The full original row(s) of a key (all columns, including ignored ones), read back from the source data.
     * key = raw key (values joined by \u001F, as rawKey in row responses); side = A (baseline) or B (test run).
     */
    @GetMapping("/jobs/{id}/source")
    public Map<String, Object> source(@PathVariable String id, @RequestParam String feed, @RequestParam String key,
                                      @RequestParam(defaultValue = "A") String side) throws IOException {
        ReconJob job = jobs.done(id);
        if (!side.equalsIgnoreCase("A") && !side.equalsIgnoreCase("B")) throw new IllegalArgumentException("side must be A or B");
        return lookup.lookup(job, feed, key, side);
    }

    private Map<String, Object> jobInfo(ReconJob j, boolean full) { return jobJson.map(j, full); }

    /** Scope of a view: whole feed, or the rows reached through a link (dir=down: rows of link.to; up: rows of link.from). */
    private ResultViews.Scope scope(ReconJob job, String feed, String link, String dir, List<String> groups) {
        if (link == null || link.isBlank() || groups == null || groups.isEmpty()) return ResultViews.Scope.ALL;
        ReconSetup.Link l = job.setup.link(link);
        if (l == null) throw new NoSuchElementException("No link " + link);
        boolean up = "up".equals(dir);
        // the direction follows from the feed when only one end of the link is this feed (dir only matters for self-links)
        if (!feed.equals(up ? l.from : l.to) && feed.equals(up ? l.to : l.from)) up = !up;
        if (!feed.equals(up ? l.from : l.to)) throw new IllegalArgumentException("Link " + link + " does not lead to feed " + feed);
        List<String> cols = up ? l.fromColumns : l.toColumns;
        Set<String> g = new LinkedHashSet<>(groups);
        job.ensure(feed, cols, g);          // on-demand feed: diff just these linked rows (no-op otherwise)
        DiffResult r = job.result(feed);
        if (r.keyColumns.equals(cols)) return new ResultViews.Scope(-1, g, true);
        int gi = r.groupingIndex(up ? ReconSetup.fromGrouping(l) : ReconSetup.toGrouping(l));
        return new ResultViews.Scope(gi, g, false);
    }

    private String feedOrFirst(ReconJob job, String feed) {
        if (feed == null || feed.isBlank()) return job.setup.feeds.get(0).id;
        if (job.result(feed) == null) throw new NoSuchElementException("No feed " + feed + " in this reconciliation");
        return feed;
    }

    /** Adds onDemand / diffedValues to a response about an on-demand feed. */
    private static Map<String, Object> withOnDemand(ReconJob job, String feed, Map<String, Object> m) {
        Map<String, Object> od = job.onDemandInfo(feed);
        if (od == null) return m;
        Map<String, Object> out = new LinkedHashMap<>(m);
        out.putAll(od);
        return out;
    }

    /**
     * View parameters shared by /summary, /rows, /explain and /export (GET query parameters or POST JSON body).
     * Scope: link+dir+group (rows reached through a link), link2+dir2+group2 (a second link, intersected), keys
     * (explicit raw keys, intersected). Without any: the whole feed.
     */
    public record ViewParams(String feed, String tab, String link, String dir, List<String> group,
                             String link2, String dir2, List<String> group2, List<String> keys,
                             String grouping, String filter, String column, String search, String sort,
                             Integer page, Integer size, String key, String measure, String review) {
        String tabOr() { return tab == null || tab.isBlank() ? "compare" : tab; }
        String filterOr() { return filter == null || filter.isBlank() ? "diffs" : filter; }
        int pageOr() { return page == null ? 0 : page; }
        int sizeOr() { return Math.min(Math.max(size == null ? 50 : size, 1), 1000); }
    }

    private static boolean has(String link, List<String> groups) {
        return link != null && !link.isBlank() && groups != null && !groups.isEmpty();
    }

    /** Scope from view parameters; several filters are intersected into an explicit key list. */
    private ResultViews.Scope scope(ReconJob job, String feed, ViewParams p) {
        List<ResultViews.Scope> parts = new ArrayList<>();
        if (has(p.link(), p.group())) parts.add(scope(job, feed, p.link(), p.dir() == null ? "down" : p.dir(), p.group()));
        if (has(p.link2(), p.group2())) parts.add(scope(job, feed, p.link2(), p.dir2() == null ? "down" : p.dir2(), p.group2()));
        if (p.keys() != null && !p.keys().isEmpty()) {
            if (p.keys().size() > 100_000) throw new IllegalArgumentException("At most 100000 keys");
            job.ensure(feed, job.result(feed).keyColumns, p.keys());
            parts.add(new ResultViews.Scope(-1, new LinkedHashSet<>(p.keys()), true));
        }
        if (parts.isEmpty()) return ResultViews.Scope.ALL;
        if (parts.size() == 1) return parts.get(0);
        ResultIndex ix = job.index(feed);
        Set<String> keys = null;
        for (ResultViews.Scope sc : parts) {
            Set<String> k = new LinkedHashSet<>();
            for (ResultIndex.Entry e : ResultViews.rows(ix, sc)) k.add(e.key());
            if (keys == null) keys = k; else keys.retainAll(k);
        }
        return new ResultViews.Scope(-1, keys, true);
    }

    private Map<String, Object> summaryOf(ReconJob job, ViewParams p) {
        String f = feedOrFirst(job, p.feed());
        ResultViews.Scope sc = scope(job, f, p);
        Map<String, Object> m = new LinkedHashMap<>(ResultViews.summary(job.index(f), sc));
        m.put("review", review.counts(job, f, sc));
        if (sc.all() && job.isOnDemand(f)) {
            // only the keys drilled into so far were diffed: never report MATCH for the whole feed
            m.put("status", job.feedStatus(f));
            m.put("partial", true);
        }
        return withOnDemand(job, f, m);
    }

    /** Summary of a feed (or of a scope). Adds review: counts by review status and unexplained rows / deltas. */
    @GetMapping("/jobs/{id}/summary")
    public Map<String, Object> summary(@PathVariable String id, @RequestParam(required = false) String feed,
                                       @RequestParam(required = false) String link, @RequestParam(defaultValue = "down") String dir,
                                       @RequestParam(required = false) List<String> group,
                                       @RequestParam(required = false) String link2, @RequestParam(defaultValue = "down") String dir2,
                                       @RequestParam(required = false) List<String> group2,
                                       @RequestParam(required = false) List<String> keys) {
        return summaryOf(jobs.done(id), new ViewParams(feed, null, link, dir, group, link2, dir2, group2, keys,
                null, null, null, null, null, null, null, null, null, null));
    }

    /** Same as GET /summary with the parameters in a JSON body (for long key lists). */
    @PostMapping("/jobs/{id}/summary")
    public Map<String, Object> summaryPost(@PathVariable String id, @RequestBody ViewParams p) {
        return summaryOf(jobs.done(id), p);
    }

    /**
     * Rows of a feed. tab: compare (matched keys; filter diffs|all|equal), issues (every row with a difference or on
     * one side only), onlyA, onlyB, dups, groups (needs grouping; sort=name|issues|rows). sort: a column; numeric
     * columns sort by |change|. Every response carries keyColumns, columns, headersA and headersB.
     */
    @GetMapping("/jobs/{id}/rows")
    public Map<String, Object> rows(@PathVariable String id,
                                    @RequestParam(required = false) String feed,
                                    @RequestParam(defaultValue = "compare") String tab,
                                    @RequestParam(required = false) String link,
                                    @RequestParam(defaultValue = "down") String dir,
                                    @RequestParam(required = false) List<String> group,
                                    @RequestParam(required = false) String link2,
                                    @RequestParam(defaultValue = "down") String dir2,
                                    @RequestParam(required = false) List<String> group2,
                                    @RequestParam(required = false) List<String> keys,
                                    @RequestParam(required = false) String grouping,
                                    @RequestParam(defaultValue = "diffs") String filter,
                                    @RequestParam(required = false) String column,
                                    @RequestParam(required = false) String search,
                                    @RequestParam(required = false) String sort,
                                    @RequestParam(defaultValue = "0") int page,
                                    @RequestParam(defaultValue = "50") int size,
                                    @RequestParam(required = false) String review) {
        return rowsOf(jobs.done(id), new ViewParams(feed, tab, link, dir, group, link2, dir2, group2, keys, grouping,
                filter, column, search, sort, page, size, null, null, review));
    }

    /** Same as GET /rows with the parameters in a JSON body (for long key lists, e.g. a driver's scope.keys). */
    @PostMapping("/jobs/{id}/rows")
    public Map<String, Object> rowsPost(@PathVariable String id, @RequestBody ViewParams p) {
        return rowsOf(jobs.done(id), p);
    }

    private Map<String, Object> rowsOf(ReconJob job, ViewParams p) {
        String f = feedOrFirst(job, p.feed());
        String tab = p.tabOr();
        DiffResult r = job.result(f);
        var q = new ResultViews.Query(p.filterOr(), p.column(), p.search(), p.sort(), p.pageOr(), p.sizeOr());
        if ("dups".equals(tab)) {
            Map<String, Object> m = new LinkedHashMap<>();
            List<Map<String, Object>> dl = new ArrayList<>();
            for (DiffResult.DuplicateKey d : r.duplicates) {
                Map<String, Object> x = new LinkedHashMap<>();
                x.put("side", DiffResult.side(d.side()));
                x.put("key", d.key());
                x.put("count", d.count());
                x.put("lines", d.lines());
                dl.add(x);
            }
            m.put("rows", dl);
            m.put("total", r.duplicates.size());
            m.put("truncated", r.duplicatesTruncated);
            ResultViews.layout(r, m);
            return withOnDemand(job, f, m);
        }
        if ("groups".equals(tab)) {
            String grouping = p.grouping();
            int gi = grouping == null ? (r.groupingNames.isEmpty() ? -1 : 0) : r.groupingIndex(grouping);
            if (gi < 0) throw new IllegalArgumentException("Feed " + f + " has no grouping " + grouping);
            return withOnDemand(job, f, ResultViews.groupsPage(r, gi, q));
        }
        ResultViews.Scope sc = scope(job, f, p);
        ReconGraph graph = new ReconGraph(job);
        java.util.function.Predicate<ResultIndex.Entry> keep = null;
        String rv = blank(p.review());
        if (rv != null) {
            // effective review status filter: unexplained (not EXPECTED / EXPLAINED), a status, or UNREVIEWED
            String want = rv.toUpperCase(Locale.ROOT);
            if (!List.of("UNEXPLAINED", "EXPECTED", "EXPLAINED", "DEFECT", "OPEN", "UNREVIEWED").contains(want))
                throw new IllegalArgumentException("review must be unexplained, EXPECTED, EXPLAINED, DEFECT, OPEN or UNREVIEWED");
            ReconGraph rg = new ReconGraph(job, review.snapshot(job.id));
            keep = e -> {
                if (!e.hasIssue()) return false;
                var ef = rg.effective(f, e);
                return switch (want) {
                    case "UNEXPLAINED" -> ef == null || !ef.explained();
                    case "UNREVIEWED" -> ef == null;
                    default -> ef != null && want.equals(ef.status());
                };
            };
        }
        return withOnDemand(job, f, ResultViews.page(job.index(f), sc, tab, q, e -> graph.rowLinks(f, e), review.rowAnnotations(job, f), keep));
    }

    /**
     * One row by raw key, in the /rows row shape (cells or row, links, annotation, status) plus keyColumns, columns,
     * headersA, headersB and headers (the side's headers for a row on one side only). 404 if the key is not stored.
     */
    @GetMapping("/jobs/{id}/row")
    public Map<String, Object> row(@PathVariable String id, @RequestParam(required = false) String feed, @RequestParam String key) {
        ReconJob job = jobs.done(id);
        String f = feedOrFirst(job, feed);
        ResultIndex ix = job.index(f);
        if (ix.byKey(key) == null && job.ensure(f, job.result(f).keyColumns, List.of(key))) ix = job.index(f);
        ResultIndex.Entry e = ix.byKey(key);
        if (e == null) throw new NoSuchElementException("No row " + ResultViews.display(key) + " in " + f);
        DiffResult r = ix.result();
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("feed", f);
        ResultViews.layout(r, m);
        if (e.kind() == ResultIndex.Kind.ONLY_A) m.put("headers", r.headersA);
        if (e.kind() == ResultIndex.Kind.ONLY_B) m.put("headers", r.headersB);
        ReconGraph graph = new ReconGraph(job);
        Map<String, Object> rj = ResultViews.rowJson(r, e, x -> graph.rowLinks(f, x), review.rowAnnotations(job, f));
        rj.put("changes", ix.changes(e));
        m.put("row", rj);
        return withOnDemand(job, f, m);
    }

    /**
     * Root-cause attribution: one row (key), several rows (keys, or a link/group scope on this feed) or the whole feed.
     * Drivers carry driverId, ownColumns, scope (row keys), annotation and review counts; each link a reconciliation.
     */
    @GetMapping("/jobs/{id}/explain")
    public Map<String, Object> explain(@PathVariable String id, @RequestParam(required = false) String feed,
                                       @RequestParam(required = false) String key, @RequestParam(required = false) List<String> keys,
                                       @RequestParam(required = false) String link, @RequestParam(defaultValue = "down") String dir,
                                       @RequestParam(required = false) List<String> group,
                                       @RequestParam(required = false) String measure) {
        return explainOf(jobs.done(id), new ViewParams(feed, null, link, dir, group, null, null, null, keys,
                null, null, null, null, null, null, null, blank(key), blank(measure), null));
    }

    @PostMapping("/jobs/{id}/explain")
    public Map<String, Object> explainPost(@PathVariable String id, @RequestBody ViewParams p) {
        return explainOf(jobs.done(id), p);
    }

    private Map<String, Object> explainOf(ReconJob job, ViewParams p) {
        String f = feedOrFirst(job, p.feed());
        List<String> keys = null;
        if (p.key() != null && !p.key().isEmpty()) keys = List.of(p.key());
        else if (has(p.link(), p.group()) || has(p.link2(), p.group2()) || (p.keys() != null && !p.keys().isEmpty())) {
            ResultViews.Scope sc = scope(job, f, p);
            keys = ResultViews.rows(job.index(f), sc).stream().map(ResultIndex.Entry::key).toList();
        }
        return new ReconGraph(job, review.snapshot(job.id)).explainRows(f, keys, blank(p.measure()));
    }

    /** Changed rows of a (reference) feed, with what references them and whether those changed. */
    @GetMapping("/jobs/{id}/impact")
    public List<Map<String, Object>> impact(@PathVariable String id, @RequestParam String feed,
                                            @RequestParam(defaultValue = "200") int limit) {
        ReconJob job = jobs.done(id);
        return new ReconGraph(job, review.snapshot(job.id)).impact(feedOrFirst(job, feed), limit);
    }

    @GetMapping("/jobs/{id}/export")
    public ResponseEntity<StreamingResponseBody> export(@PathVariable String id, @RequestParam(required = false) String feed,
                                                        @RequestParam(required = false) String link,
                                                        @RequestParam(defaultValue = "down") String dir,
                                                        @RequestParam(required = false) List<String> group,
                                                        @RequestParam(required = false) String link2,
                                                        @RequestParam(defaultValue = "down") String dir2,
                                                        @RequestParam(required = false) List<String> group2,
                                                        @RequestParam(required = false) List<String> keys) {
        ReconJob job = jobs.done(id);
        String f = feedOrFirst(job, feed);
        ViewParams p = new ViewParams(f, null, link, dir, group, link2, dir2, group2, keys, null, null, null, null, null, null, null, null, null, null);
        ResultViews.Scope sc = scope(job, f, p);
        String label = sc.groups() == null ? null
                : sc.groups().size() > 5 ? sc.groups().size() + " rows"
                : String.join(", ", sc.groups().stream().map(ResultViews::display).toList());
        String file = (job.setup.name + "_" + f + (label == null ? "" : "_" + label) + "_" + id)
                .replaceAll("[^A-Za-z0-9._-]", "_");
        if (file.length() > 120) file = file.substring(0, 120);
        Map<String, Object> det = new LinkedHashMap<>();
        det.put("feed", f);
        det.put("scope", label);
        audit.record("EXPORT", id, det);
        var snap = review.snapshot(job.id);
        Map<String, Object> sums = review.counts(job, f, sc);
        StreamingResponseBody body = out -> ExcelExporter.write(job, f, sc, label, snap, sums, out);
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + file + ".xlsx\"")
                .contentType(MediaType.parseMediaType("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"))
                .body(body);
    }

    // ------------------------------------------------------------------ review and sign-off
    /** Annotations of a job, newest first. current=true: only the latest per target. Filters: feed, key, type. */
    @GetMapping("/jobs/{id}/annotations")
    public Map<String, Object> annotations(@PathVariable String id, @RequestParam(required = false) String feed,
                                           @RequestParam(required = false) String key, @RequestParam(required = false) String type,
                                           @RequestParam(defaultValue = "false") boolean current) {
        ReconJob job = jobs.get(id);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("jobId", job.id);
        m.put("annotations", review.annotations(job.id, blank(feed), blank(key), blank(type), current));
        m.put("locked", review.snapshot(job.id).approved());
        return m;
    }

    @PostMapping("/jobs/{id}/annotations")
    public Map<String, Object> annotate(@PathVariable String id, @RequestBody ReviewService.AnnotationRequest req) {
        ReconJob job = jobs.done(id);
        List<ReviewEvent> created = review.annotate(job, req);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("jobId", job.id);
        m.put("annotations", created);
        m.put("review", review.jobReview(job));
        return m;
    }

    /** Body of POST /api/jobs/{id}/annotations/{annotationId}/rule. */
    public record RuleFromAnnotation(String template, com.recon.template.TemplateRule.Band band, String expires) {}

    /** Save an existing annotation as a template rule, with its reviewed values (role APPROVER). */
    @PostMapping("/jobs/{id}/annotations/{annotationId}/rule")
    public com.recon.template.TemplateRule ruleFromAnnotation(@PathVariable String id, @PathVariable String annotationId,
                                                              @RequestBody(required = false) RuleFromAnnotation req) {
        ReconJob job = jobs.done(id);
        RuleFromAnnotation r = req == null ? new RuleFromAnnotation(null, null, null) : req;
        return review.ruleFromAnnotation(job, annotationId, r.template(), r.band(), r.expires());
    }

    /** Whole-job review state: unexplained rows per feed and in total, sign-off state. */
    @GetMapping("/jobs/{id}/review")
    public Map<String, Object> jobReview(@PathVariable String id) {
        return review.jobReview(jobs.done(id));
    }

    @GetMapping("/jobs/{id}/signoff")
    public Map<String, Object> signoff(@PathVariable String id) {
        return review.signoffState(jobs.get(id));
    }

    public record SignoffRequest(String decision, String comment) {}

    @PostMapping("/jobs/{id}/signoff")
    public Map<String, Object> signoff(@PathVariable String id, @RequestBody SignoffRequest req) {
        ReconJob job = jobs.done(id);
        review.signoff(job, req.decision(), req.comment());
        return review.signoffState(job);
    }

    private static String blank(String s) { return s == null || s.isEmpty() ? null : s; }
}
