package com.recon.web;

import com.recon.engine.DiffResult;
import com.recon.engine.FeedConfig;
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

    public ApiController(UploadStore uploads, FeedStore feeds, JobService jobs, DemoData demo,
                         SourceResolver sources, SourceLookup lookup) {
        this.uploads = uploads;
        this.feeds = feeds;
        this.jobs = jobs;
        this.demo = demo;
        this.sources = sources;
        this.lookup = lookup;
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
    public FeedConfig saveFeed(@RequestBody FeedConfig cfg) { return feeds.save(cfg); }

    @DeleteMapping("/feeds/{name}")
    public void deleteFeed(@PathVariable String name) throws IOException { feeds.delete(name); }

    // ------------------------------------------------------------------ reconciliations
    @PostMapping("/jobs")
    public Map<String, Object> run(@RequestBody ReconSetup setup) {
        return jobInfo(jobs.submit(setup), false);
    }

    @PostMapping("/demo")
    public Map<String, Object> demo() throws IOException {
        return jobInfo(jobs.submit(demo.setup()), false);
    }

    @GetMapping("/jobs")
    public List<Map<String, Object>> list() {
        return jobs.list().stream().map(j -> jobInfo(j, false)).toList();
    }

    @GetMapping("/jobs/{id}")
    public Map<String, Object> job(@PathVariable String id) {
        return jobInfo(jobs.get(id), true);
    }

    /** Delete a finished reconciliation from memory and from the result store. */
    @DeleteMapping("/jobs/{id}")
    public Map<String, Object> deleteJob(@PathVariable String id) throws IOException {
        jobs.get(id);
        jobs.delete(id);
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

    private Map<String, Object> jobInfo(ReconJob j, boolean full) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", j.id);
        m.put("name", j.setup.name);
        m.put("status", j.status);
        m.put("message", j.message);
        m.put("error", j.error);
        m.put("created", j.created.toString());
        m.put("finished", j.finished == null ? null : j.finished.toString());
        List<Map<String, Object>> feeds = new ArrayList<>();
        for (ReconSetup.Feed f : j.setup.feeds) {
            Map<String, Object> fm = new LinkedHashMap<>();
            fm.put("id", f.id);
            fm.put("name", f.config.name);
            fm.put("keyColumns", f.config.keyColumns);
            String st = j.feedStatus(f.id);
            if (st != null) fm.put("status", st);
            Map<String, Object> od = j.onDemandInfo(f.id);
            if (od != null) fm.putAll(od);
            if (full && j.status == ReconJob.Status.DONE && j.result(f.id) != null) {
                Map<String, Object> sm = ResultViews.summary(j.index(f.id), ResultViews.Scope.ALL);
                if (od != null) sm.putAll(od);
                fm.put("summary", sm);
            }
            feeds.add(fm);
        }
        m.put("feeds", feeds);
        m.put("links", j.setup.links);
        if (full) {
            m.put("setup", j.setup);
            m.put("log", j.logCopy());
        }
        return m;
    }

    /** Scope of a view: whole feed, or the rows reached through a link (dir=down: rows of link.to; up: rows of link.from). */
    private ResultViews.Scope scope(ReconJob job, String feed, String link, String dir, List<String> groups) {
        if (link == null || link.isBlank() || groups == null || groups.isEmpty()) return ResultViews.Scope.ALL;
        ReconSetup.Link l = job.setup.link(link);
        if (l == null) throw new NoSuchElementException("No link " + link);
        boolean up = "up".equals(dir);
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

    @GetMapping("/jobs/{id}/summary")
    public Map<String, Object> summary(@PathVariable String id, @RequestParam(required = false) String feed,
                                       @RequestParam(required = false) String link, @RequestParam(defaultValue = "down") String dir,
                                       @RequestParam(required = false) List<String> group) {
        ReconJob job = jobs.done(id);
        String f = feedOrFirst(job, feed);
        ResultViews.Scope sc = scope(job, f, link, dir, group);
        return withOnDemand(job, f, ResultViews.summary(job.index(f), sc));
    }

    /**
     * Rows of a feed. tab: compare (matched keys; filter diffs|all|equal), issues (every row with a difference or on
     * one side only), onlyA, onlyB, dups, groups (needs grouping). sort: a column; numeric columns sort by |change|.
     */
    @GetMapping("/jobs/{id}/rows")
    public Map<String, Object> rows(@PathVariable String id,
                                    @RequestParam(required = false) String feed,
                                    @RequestParam(defaultValue = "compare") String tab,
                                    @RequestParam(required = false) String link,
                                    @RequestParam(defaultValue = "down") String dir,
                                    @RequestParam(required = false) List<String> group,
                                    @RequestParam(required = false) String grouping,
                                    @RequestParam(defaultValue = "diffs") String filter,
                                    @RequestParam(required = false) String column,
                                    @RequestParam(required = false) String search,
                                    @RequestParam(required = false) String sort,
                                    @RequestParam(defaultValue = "0") int page,
                                    @RequestParam(defaultValue = "50") int size) {
        ReconJob job = jobs.done(id);
        String f = feedOrFirst(job, feed);
        ResultViews.Scope sc = scope(job, f, link, dir, group);
        DiffResult r = job.result(f);
        var q = new ResultViews.Query(filter, column, search, sort, page, Math.min(Math.max(size, 1), 1000));
        if ("dups".equals(tab)) return withOnDemand(job, f, Map.of("rows", r.duplicates, "total", r.duplicates.size(), "truncated", r.duplicatesTruncated));
        if ("groups".equals(tab)) {
            int gi = grouping == null ? (r.groupingNames.isEmpty() ? -1 : 0) : r.groupingIndex(grouping);
            if (gi < 0) throw new IllegalArgumentException("Feed " + f + " has no grouping " + grouping);
            return withOnDemand(job, f, ResultViews.groupsPage(r, gi, q));
        }
        ReconGraph graph = new ReconGraph(job);
        return withOnDemand(job, f, ResultViews.page(job.index(f), sc, tab, q, e -> graph.rowLinks(f, e)));
    }

    /** Root-cause attribution for one row (key = raw key) or for a whole feed (no key). */
    @GetMapping("/jobs/{id}/explain")
    public Map<String, Object> explain(@PathVariable String id, @RequestParam(required = false) String feed,
                                       @RequestParam(required = false) String key, @RequestParam(required = false) String measure) {
        ReconJob job = jobs.done(id);
        return new ReconGraph(job).explain(feedOrFirst(job, feed), blank(key), blank(measure));
    }

    /** Changed rows of a (reference) feed, with what references them and whether those changed. */
    @GetMapping("/jobs/{id}/impact")
    public List<Map<String, Object>> impact(@PathVariable String id, @RequestParam String feed,
                                            @RequestParam(defaultValue = "200") int limit) {
        ReconJob job = jobs.done(id);
        return new ReconGraph(job).impact(feedOrFirst(job, feed), limit);
    }

    @GetMapping("/jobs/{id}/export")
    public ResponseEntity<StreamingResponseBody> export(@PathVariable String id, @RequestParam(required = false) String feed,
                                                        @RequestParam(required = false) String link,
                                                        @RequestParam(defaultValue = "down") String dir,
                                                        @RequestParam(required = false) List<String> group) {
        ReconJob job = jobs.done(id);
        String f = feedOrFirst(job, feed);
        ResultViews.Scope sc = scope(job, f, link, dir, group);
        String label = sc.groups() == null ? null : String.join(", ", sc.groups().stream().map(ResultViews::display).toList());
        String file = (job.setup.name + "_" + f + (label == null ? "" : "_" + label) + "_" + id)
                .replaceAll("[^A-Za-z0-9._-]", "_");
        if (file.length() > 120) file = file.substring(0, 120);
        StreamingResponseBody body = out -> ExcelExporter.write(job, f, sc, label, out);
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + file + ".xlsx\"")
                .contentType(MediaType.parseMediaType("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"))
                .body(body);
    }

    private static String blank(String s) { return s == null || s.isEmpty() ? null : s; }
}
