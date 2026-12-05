package com.recon.service;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.recon.engine.DiffResult;

import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * One reconciliation. Its results live in memory while it is used; finished jobs are persisted to the result store
 * and can be reloaded on any server (results per feed are loaded lazily on first access).
 */
public class ReconJob {
    /** CANCELLED: stopped by a user (terminal, like DONE and FAILED). */
    public enum Status { QUEUED, RUNNING, DONE, FAILED, CANCELLED }

    public String id;
    public ReconSetup setup;
    public Instant created = Instant.now();
    public volatile Instant finished;
    public volatile Status status = Status.QUEUED;
    public volatile String message = "Queued";
    public volatile String error;
    /** Who started the job (authenticated user, X-User header, CLI user or "anonymous"); CLI: "alice (via CLI as os-user)". */
    public String runBy;
    /**
     * Every identity behind the run (CLI: the --user name, the OS user and a CI user such as GITHUB_ACTOR), so the
     * four-eyes check treats the job as run by all of them. Empty for web runs (runBy alone).
     */
    public List<String> runIdentities = new ArrayList<>();
    /** A user asked to cancel the job (checked between steps of the run). */
    public volatile boolean cancelRequested;
    /** Who cancelled the job. */
    public volatile String cancelledBy;
    /** Application version that ran the job. */
    public String appVersion;
    public volatile Instant started;
    public final List<String> log = new ArrayList<>();
    /** Diff result per feed id, in setup order. Loaded lazily for jobs restored from the result store. */
    public final Map<String, DiffResult> results = Collections.synchronizedMap(new LinkedHashMap<>());
    /** Per feed: inputs used, status, source index and on-demand coverage. Persisted in job.json. */
    public final Map<String, FeedState> feeds = new ConcurrentHashMap<>();

    @JsonIgnore
    private final transient Map<String, ResultIndex> indexes = new ConcurrentHashMap<>();
    /** Loads a stored result (set for persisted jobs). */
    @JsonIgnore
    transient ResultLoader loader;
    /** Runs on-demand diffs (set by JobService). */
    @JsonIgnore
    transient OnDemand onDemand;
    /** recon.source-cache=memory: feed + side -> raw key -> source rows. */
    @JsonIgnore
    final transient Map<String, Map<String, List<String[]>>> sourceCache = new ConcurrentHashMap<>();

    /** Derived attribution settings (inferred dependent / derived columns), keyed by link / feed and result identity. */
    @JsonIgnore
    final transient Map<String, Object> attributionCache = new ConcurrentHashMap<>();

    public interface ResultLoader { DiffResult load(ReconJob job, String feedId); }

    public interface OnDemand { boolean ensure(ReconJob job, String feedId, List<String> columns, Collection<String> values); }

    /** Where an input was read from, and its fingerprint at run time. */
    public static class SourceInfo {
        public String ref;
        public String location;
        public String fileName;
        public long bytes;
        public long modified;
        /** modified as ISO-8601. */
        public String modifiedAt;
        /** SHA-256 of the input (hex), recorded for the audit trail (null if checksums are off or failed). */
        public String sha256;
    }

    /** Values of some columns that an on-demand feed has been diffed for. */
    public static class Coverage {
        public List<String> columns = new ArrayList<>();
        public Set<String> values = new LinkedHashSet<>();

        public Coverage() {}

        public Coverage(List<String> columns) { this.columns = new ArrayList<>(columns); }
    }

    public static class FeedState {
        /** MATCH / DIFF once diffed (ON_DEMAND for an on-demand feed not drilled into yet). */
        public String status;
        public boolean onDemand;
        public SourceInfo baseline, testrun;
        /** Engine partitions; the source index has this many partition files per side. */
        public int partitions;
        /** Key-hash partitions of the raw inputs are kept in the store (src/&lt;feed&gt;/{a,b}-&lt;p&gt;.bin.gz). */
        public boolean sourceIndex;
        /** A result file is stored for this feed. */
        public boolean stored;
        /** On-demand feeds: what has been diffed so far. */
        public List<Coverage> coverage = new ArrayList<>();

        public Coverage coverage(List<String> columns) {
            for (Coverage c : coverage) if (c.columns.equals(columns)) return c;
            return null;
        }

        public int coveredValues() { return coverage.stream().mapToInt(c -> c.values.size()).sum(); }
    }

    /** True when who ran this job: runBy or any of runIdentities (case-insensitive). */
    public boolean ranBy(String who) {
        if (who == null || who.isBlank()) return false;
        if (who.equalsIgnoreCase(runBy == null ? "" : runBy)) return true;
        for (String i : runIdentities) if (who.equalsIgnoreCase(i)) return true;
        return false;
    }

    public boolean terminal() { return status == Status.DONE || status == Status.FAILED || status == Status.CANCELLED; }

    public ReconJob() {}

    public ReconJob(String id, ReconSetup setup) {
        this.id = id;
        this.setup = setup;
    }

    public synchronized void progress(String msg) {
        message = msg;
        log.add(Instant.now() + "  " + msg);
    }

    public synchronized List<String> logCopy() { return new ArrayList<>(log); }

    public FeedState feedState(String feedId) { return feeds.computeIfAbsent(feedId, k -> new FeedState()); }

    public DiffResult result(String feedId) {
        DiffResult r = results.get(feedId);
        if (r != null || loader == null) return r;
        FeedState fs = feeds.get(feedId);
        if (fs == null || !fs.stored) return null;
        synchronized (this) {
            r = results.get(feedId);
            if (r == null) {
                r = loader.load(this, feedId);
                if (r != null) results.put(feedId, r);
            }
        }
        return r;
    }

    /** Replace a feed's result (on-demand diffs grow it); drops the cached index. */
    public synchronized void setResult(String feedId, DiffResult r) {
        results.put(feedId, r);
        indexes.remove(feedId);
    }

    /** Drop loaded results, indexes and cached source rows (they reload from the result store on next use). */
    public synchronized void unload() {
        if (loader == null) return;
        if (feeds.values().stream().anyMatch(f -> !f.stored)) return;
        results.clear();
        indexes.clear();
        sourceCache.clear();
    }

    /** Status of a feed without loading its result. */
    public String feedStatus(String feedId) {
        DiffResult r = results.get(feedId);
        FeedState fs = feeds.get(feedId);
        if (fs != null && fs.onDemand && fs.coverage.stream().allMatch(c -> c.values.isEmpty())) return "ON_DEMAND";
        // an on-demand feed is only partly diffed: differences found so far are real, but it is never a MATCH
        if (r != null) return fs != null && fs.onDemand && "MATCH".equals(r.status()) ? "ON_DEMAND" : r.status();
        return fs == null ? null : fs.status;
    }

    public ResultIndex index(String feedId) {
        DiffResult r = result(feedId);
        if (r == null) return null;
        return indexes.computeIfAbsent(feedId, k -> new ResultIndex(r));
    }

    public boolean isOnDemand(String feedId) {
        FeedState fs = feeds.get(feedId);
        return fs != null && fs.onDemand;
    }

    /** True if an on-demand feed has already been diffed for all of these values (always true for normal feeds). */
    public boolean covered(String feedId, List<String> columns, Collection<String> values) {
        if (!isOnDemand(feedId)) return true;
        Coverage c = feeds.get(feedId).coverage(columns);
        if (c == null) return values.isEmpty();
        synchronized (c) { return c.values.containsAll(values); }
    }

    /**
     * Make sure an on-demand feed has been diffed for rows whose {@code columns} have one of {@code values}
     * (runs a filtered diff if needed). Returns true if a diff ran. No-op for feeds diffed up front.
     */
    public boolean ensure(String feedId, List<String> columns, Collection<String> values) {
        if (!isOnDemand(feedId) || onDemand == null || values == null || values.isEmpty()) return false;
        if (covered(feedId, columns, values)) return false;
        return onDemand.ensure(this, feedId, columns, values);
    }

    /** JSON fragment for responses about an on-demand feed (null for feeds diffed up front). */
    public Map<String, Object> onDemandInfo(String feedId) {
        if (!isOnDemand(feedId)) return null;
        FeedState fs = feeds.get(feedId);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("onDemand", true);
        List<Map<String, Object>> dv = new ArrayList<>();
        for (Coverage c : fs.coverage) {
            List<String> vals;
            synchronized (c) { vals = c.values.stream().map(ResultViews::display).toList(); }
            dv.add(Map.of("columns", c.columns, "values", vals));
        }
        m.put("diffedValues", dv);
        m.put("diffedCount", fs.coveredValues());
        return m;
    }

    /** Rough heap held by this job's loaded results (kept detail rows dominate). */
    public long estimatedBytes() {
        long total = 0;
        synchronized (results) {
            for (DiffResult r : results.values()) {
                long kept = (long) r.diffRows.size() + r.equalRows.size() + r.onlyARows.size() + r.onlyBRows.size();
                long perRow = r.detailRowBytes > 0 ? r.detailRowBytes : 2L * 60 * Math.max(1, r.compareColumns.size()) + 200;
                total += kept * (perRow + 150);   // + index entry
            }
        }
        return total;
    }
}
