package com.recon.service;

import com.recon.engine.DiffRequest;
import com.recon.engine.DiffResult;
import com.recon.engine.EngineSettings;
import com.recon.engine.FeedConfig;
import com.recon.store.S3Access;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.net.InetAddress;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;

/**
 * Runs reconciliations asynchronously, persists them to the result store and serves them back.
 *
 * Statelessness: a job running on this node is held in {@code running}; every finished job is written to the
 * {@link JobRepository} and can be reloaded by any node. {@code known} caches job metadata; the results of at most
 * {@code recon.job-cache-size} jobs are kept loaded (LRU), the others are dropped and reload lazily on next use.
 */
@Service
public class JobService {
    private static final Logger log = LoggerFactory.getLogger(JobService.class);

    private final DiffRunner runner;
    private final UploadStore uploads;
    private final SourceResolver sources;
    private final JobRepository repo;
    private final Path workDir;
    private final EngineSettings settings = new EngineSettings();
    private final int cacheSize;
    private final double cacheMemoryFraction;
    private final int listLimit;
    private final boolean keepSourceIndex;
    private final Duration staleAfter;
    private final int retentionDays;
    private final String node;

    /** Hooks around a job's life: beforeDone runs after all feeds are diffed and saved, before status DONE. */
    public interface JobListener {
        default void submitted(ReconJob job) {}
        default void beforeDone(ReconJob job) {}
        default void finished(ReconJob job) {}
    }

    private final List<JobListener> listeners = new java.util.concurrent.CopyOnWriteArrayList<>();
    private boolean checksumsOn = true;
    private io.micrometer.core.instrument.MeterRegistry meters;
    private final ExecutorService hashing = Executors.newFixedThreadPool(2, r -> {
        Thread t = new Thread(r, "recon-sha256");
        t.setDaemon(true);
        return t;
    });

    public void addListener(JobListener l) { listeners.add(l); }

    /** recon.audit.checksums: SHA-256 of every input (computed while uploading / downloading, else alongside the diff). */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setChecksums(@Value("${recon.audit.checksums:true}") boolean on) { this.checksumsOn = on; }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setMeterRegistry(io.micrometer.core.instrument.MeterRegistry meters) {
        this.meters = meters;
        if (meters != null) {
            io.micrometer.core.instrument.Gauge.builder("recon.jobs.running", running, Map::size)
                    .description("Reconciliations running on this node").register(meters);
            io.micrometer.core.instrument.Gauge.builder("recon.jobs.loaded", loaded, m -> { synchronized (m) { return m.size(); } })
                    .description("Reconciliations with results loaded in memory").register(meters);
        }
    }

    private final Map<String, ReconJob> running = new ConcurrentHashMap<>();
    /** Jobs whose final job.json is being written (the heartbeat must not overwrite it with a stale status). */
    private final Set<String> finalizing = ConcurrentHashMap.newKeySet();
    private final Map<String, ReconJob> known = new ConcurrentHashMap<>();
    /** Jobs with results loaded, least recently used first. */
    private final LinkedHashMap<String, ReconJob> loaded = new LinkedHashMap<>(16, 0.75f, true);
    private final ExecutorService pool = Executors.newFixedThreadPool(2);
    private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "recon-housekeeping");
        t.setDaemon(true);
        return t;
    });

    public JobService(DiffRunner runner, UploadStore uploads, SourceResolver sources, JobRepository repo,
                      @Value("${recon.work-dir}") String workDir,
                      @Value("${recon.engine.partition-target-mb:32}") long partitionMb,
                      @Value("${recon.engine.threads:0}") int threads,
                      @Value("${recon.engine.max-detail-rows:1000000}") int maxDetail,
                      @Value("${recon.engine.max-equal-rows:200000}") int maxEqual,
                      @Value("${recon.engine.detail-memory-fraction:0.25}") double detailFraction,
                      @Value("${recon.max-jobs:20}") int maxJobs,
                      @Value("${recon.job-cache-size:0}") int cacheSize,
                      @Value("${recon.job-cache-memory-fraction:0.5}") double cacheMemoryFraction,
                      @Value("${recon.job-list-limit:500}") int listLimit,
                      @Value("${recon.source-index:partitions}") String sourceIndex,
                      @Value("${recon.job-stale-seconds:120}") long staleSeconds,
                      @Value("${recon.result-retention-days:0}") int retentionDays) {
        this.runner = runner;
        this.uploads = uploads;
        this.sources = sources;
        this.repo = repo;
        this.workDir = Path.of(workDir, "tmp").toAbsolutePath();
        settings.partitionTargetBytes = partitionMb * 1024 * 1024;
        settings.threads = threads;
        settings.maxDetailRows = maxDetail;
        settings.maxEqualRows = maxEqual;
        settings.detailMemoryFraction = detailFraction;
        this.cacheSize = Math.max(1, cacheSize > 0 ? cacheSize : maxJobs);
        this.cacheMemoryFraction = cacheMemoryFraction <= 0 ? 0.5 : cacheMemoryFraction;
        this.listLimit = Math.max(1, listLimit);
        this.keepSourceIndex = !"none".equalsIgnoreCase(sourceIndex);
        this.staleAfter = Duration.ofSeconds(Math.max(30, staleSeconds));
        this.retentionDays = retentionDays;
        this.node = nodeName();
        long beat = Math.max(5, staleAfter.toSeconds() / 4);
        timer.scheduleAtFixedRate(this::heartbeat, beat, beat, TimeUnit.SECONDS);
        if (retentionDays > 0) timer.scheduleAtFixedRate(this::sweep, 1, 24 * 60, TimeUnit.MINUTES);
    }

    private static String nodeName() {
        String h;
        try { h = InetAddress.getLocalHost().getHostName(); } catch (Exception e) { h = "node"; }
        return h + "-" + UUID.randomUUID().toString().substring(0, 4);
    }

    public JobRepository repository() { return repo; }

    // ------------------------------------------------------------------ submit / run
    public ReconJob submit(ReconSetup setup) { return submit(setup, "anonymous"); }

    /** Start a reconciliation; user is recorded as runBy (audit trail, four-eyes sign-off). */
    public ReconJob submit(ReconSetup setup, String user) {
        validate(setup);
        ReconJob job = new ReconJob(UUID.randomUUID().toString().substring(0, 8), setup);
        job.runBy = user == null || user.isBlank() ? "anonymous" : user;
        job.appVersion = AppVersion.version();
        job.onDemand = this::ensureOnDemand;
        for (ReconSetup.Feed f : setup.feeds) {
            ReconJob.FeedState fs = job.feedState(f.id);
            fs.onDemand = f.onDemand;
        }
        running.put(job.id, job);
        known.put(job.id, job);
        persistQuietly(job);
        for (JobListener l : listeners) {
            try { l.submitted(job); } catch (RuntimeException e) { log.warn("Job listener failed", e); }
        }
        if (meters != null) meters.counter("recon.jobs.submitted").increment();
        pool.submit(() -> execute(job));
        return job;
    }

    private void validate(ReconSetup s) {
        s.normalise();
        if (s.feeds.isEmpty()) throw new IllegalArgumentException("Add at least one feed");
        if (s.feeds.get(0).onDemand)
            throw new IllegalArgumentException("The first feed is where the review starts and cannot be on-demand");
        Set<String> ids = new HashSet<>();
        for (ReconSetup.Feed f : s.feeds) {
            if (!ids.add(f.id)) throw new IllegalArgumentException("Two feeds have the id '" + f.id + "'. Give each feed a different name.");
            req(f.config, f.id);
            checkRef(f.baseline);
            checkRef(f.testrun);
        }
        for (ReconSetup.Link l : s.links) {
            ReconSetup.Feed from = s.feed(l.from), to = s.feed(l.to);
            if (from == null || to == null) throw new IllegalArgumentException("Link " + l.id + " refers to an unknown feed");
            if (l.fromColumns == null || l.fromColumns.isEmpty() || l.toColumns == null || l.fromColumns.size() != l.toColumns.size())
                throw new IllegalArgumentException("Link " + from.config.name + " → " + to.config.name + " needs the same number of columns on both sides");
            for (String c : l.fromColumns) if (from.config.ignoreColumns.contains(c))
                throw new IllegalArgumentException("Column " + c + " links " + from.config.name + " to " + to.config.name + " and cannot be ignored");
            for (String c : l.toColumns) if (to.config.ignoreColumns.contains(c))
                throw new IllegalArgumentException("Column " + c + " links " + from.config.name + " to " + to.config.name + " and cannot be ignored");
        }
        if (s.name == null || s.name.isBlank())
            s.name = String.join(" / ", s.feeds.stream().map(f -> f.config.name).toList());
    }

    /** Cheap check of a source reference at submit time (S3 objects are fetched when the job runs). */
    private void checkRef(String ref) {
        if (ref == null || ref.isBlank()) throw new IllegalArgumentException("Every feed needs a baseline and a test run file");
        if (SourceResolver.isS3(ref)) S3Access.parse(ref);
        else if (SourceResolver.isPath(ref)) uploads.allowedServerPath(ref);
        else uploads.get(ref);
    }

    private static void req(FeedConfig f, String id) {
        if (f.name == null || f.name.isBlank()) throw new IllegalArgumentException("Feed " + id + " needs a name");
        if (f.keyColumns == null || f.keyColumns.isEmpty())
            throw new IllegalArgumentException("Feed '" + f.name + "' needs at least one primary key column");
        if (f.ignoreColumns == null) f.ignoreColumns = new ArrayList<>();
    }

    /** Groupings a feed needs so links can be followed in both directions. */
    static Map<String, List<String>> groupings(ReconSetup s, ReconSetup.Feed f) {
        Map<String, List<String>> g = new LinkedHashMap<>();
        for (ReconSetup.Link l : s.links) {
            if (l.to.equals(f.id) && !l.toColumns.equals(f.config.keyColumns)) g.put(ReconSetup.toGrouping(l), l.toColumns);
            if (l.from.equals(f.id) && !l.fromColumns.equals(f.config.keyColumns)) g.put(ReconSetup.fromGrouping(l), l.fromColumns);
        }
        return g;
    }

    private void execute(ReconJob job) {
        job.status = ReconJob.Status.RUNNING;
        job.started = Instant.now();
        ReconSetup s = job.setup;
        List<Future<?>> hashes = new ArrayList<>();
        ReconJob.Status outcome = ReconJob.Status.FAILED;
        try {
            int i = 0;
            for (ReconSetup.Feed f : s.feeds) {
                String label = "Feed " + (++i) + "/" + s.feeds.size() + " (" + f.config.name + ")";
                ReconJob.FeedState fs = job.feedState(f.id);
                job.progress(label + ": reading sources");
                SourceResolver.Source a = sources.resolve(f.baseline), b = sources.resolve(f.testrun);
                fs.baseline = a.info();
                fs.testrun = b.info();
                if (checksumsOn) {
                    // known already when uploaded / downloaded; otherwise hashed next to the diff (shares the page cache)
                    hashes.add(fingerprint(fs.baseline, a.path()));
                    hashes.add(fingerprint(fs.testrun, b.path()));
                }
                DiffRequest r = request(f.config, a, b, groupings(s, f));
                if (f.onDemand) {
                    r.filters = new ArrayList<>();            // nothing requested yet: column layout only
                    job.progress(label + ": on demand, diffed when drilled into");
                } else {
                    job.progress(label + ": starting");
                    if (keepSourceIndex) r.partitionSink = repo.partitionSink(job.id, f.id);
                }
                DiffResult res = runner.run(r, m -> job.progress(label + ": " + m));
                job.setResult(f.id, res);
                fs.status = f.onDemand ? "ON_DEMAND" : res.status();
                fs.partitions = res.partitions;
                fs.sourceIndex = !f.onDemand && keepSourceIndex;
                repo.saveResult(job.id, f.id, res);
                fs.stored = true;
            }
            for (Future<?> h : hashes) {
                try { h.get(); } catch (ExecutionException e) { log.warn("Checksum failed", e.getCause()); }
            }
            for (JobListener l : listeners) {
                try { l.beforeDone(job); } catch (RuntimeException e) { log.warn("Job listener failed for {}", job.id, e); job.progress("Warning: " + e.getMessage()); }
            }
            outcome = ReconJob.Status.DONE;
            job.progress("Done");
        } catch (Throwable e) {
            log.warn("Reconciliation {} failed", job.id, e);
            job.error = e.getMessage() == null ? e.toString() : e.getMessage();
            outcome = ReconJob.Status.FAILED;
            job.progress("Failed: " + job.error);
        } finally {
            job.finished = Instant.now();
        }
        try {
            // the final job.json is written before the status changes in memory, so anyone who sees DONE here
            // (or on another server) finds the complete stored job
            finalizing.add(job.id);
            repo.saveMeta(job, node, outcome);
            job.loader = repo::loadResult;
            job.status = outcome;
            running.remove(job.id);
            finalizing.remove(job.id);
            touch(job);
        } catch (Throwable e) {
            job.status = outcome;
            finalizing.remove(job.id);
            // keep it pinned in memory so the result is not lost while this node lives
            log.warn("Could not save reconciliation {} to {}", job.id, repo.store().location(), e);
            job.progress("Warning: results could not be saved to " + repo.store().location() + ": " + e.getMessage());
        }
        if (meters != null) {
            meters.counter("recon.jobs.finished", "status", job.status.name()).increment();
            if (job.started != null)
                meters.timer("recon.job.duration", "status", job.status.name()).record(Duration.between(job.started, job.finished));
        }
        for (JobListener l : listeners) {
            try { l.finished(job); } catch (RuntimeException e) { log.warn("Job listener failed for {}", job.id, e); }
        }
    }

    private Future<?> fingerprint(ReconJob.SourceInfo info, Path p) {
        String known = uploads.checksums().cached(p);
        if (known != null) {
            info.sha256 = known;
            return CompletableFuture.completedFuture(null);
        }
        return hashing.submit(() -> {
            try {
                info.sha256 = uploads.checksums().sha256(p);
            } catch (IOException e) {
                log.warn("Could not hash {}", p, e);
            }
        });
    }

    private DiffRequest request(FeedConfig cfg, SourceResolver.Source a, SourceResolver.Source b, Map<String, List<String>> groupings) {
        DiffRequest r = new DiffRequest();
        r.config = cfg;
        r.baseline = a.path();
        r.baselineName = a.fileName();
        r.testrun = b.path();
        r.testrunName = b.fileName();
        r.groupings = new LinkedHashMap<>(groupings);
        r.workDir = workDir;
        r.settings = settings;
        return r;
    }

    // ------------------------------------------------------------------ on-demand diffs
    /**
     * Diff an on-demand feed for the rows whose {@code columns} have one of {@code values} (plus everything diffed
     * before, so the stored partial result stays one coherent, non-double-counted result). Persists the result.
     */
    boolean ensureOnDemand(ReconJob job, String feedId, List<String> columns, Collection<String> values) {
        ReconSetup.Feed f = job.setup.feed(feedId);
        ReconJob.FeedState fs = job.feedState(feedId);
        if (f == null || !fs.onDemand) return false;
        Set<String> want = new LinkedHashSet<>();
        for (String v : values) if (v != null && !v.replace(String.valueOf(DiffResult.SEP), "").isBlank()) want.add(v);
        synchronized (fs) {                                   // one on-demand diff per feed at a time
            ReconJob.Coverage cov = fs.coverage(columns);
            Set<String> missing = new LinkedHashSet<>(want);
            if (cov != null) synchronized (cov) { missing.removeAll(cov.values); }
            if (missing.isEmpty()) return false;
            if (job.status == ReconJob.Status.DONE && adoptStoredCoverage(job, feedId, fs)) {
                // another server already diffed more of this feed: start from its stored result
                cov = fs.coverage(columns);
                if (cov != null) synchronized (cov) { missing.removeAll(cov.values); }
                if (missing.isEmpty()) {
                    job.setResult(feedId, repo.loadResult(job, feedId));
                    return true;
                }
            }
            List<DiffRequest.KeyFilter> filters = new ArrayList<>();
            for (ReconJob.Coverage c : fs.coverage) {
                Set<String> v;
                synchronized (c) { v = new HashSet<>(c.values); }
                if (c.columns.equals(columns)) v.addAll(missing);
                filters.add(new DiffRequest.KeyFilter(c.columns, v));
            }
            if (cov == null) filters.add(new DiffRequest.KeyFilter(new ArrayList<>(columns), new HashSet<>(missing)));
            try {
                SourceResolver.Source a = sources.reopen(fs.baseline), b = sources.reopen(fs.testrun);
                DiffRequest r = request(f.config, a, b, groupings(job.setup, f));
                r.filters = filters;
                long t0 = System.currentTimeMillis();
                DiffResult res = runner.run(r, m -> log.debug("on-demand {}/{}: {}", job.id, feedId, m));
                if (cov == null) {
                    cov = new ReconJob.Coverage(columns);
                    fs.coverage.add(cov);
                }
                synchronized (cov) { cov.values.addAll(missing); }
                job.setResult(feedId, res);
                fs.status = res.status();
                fs.partitions = res.partitions;
                job.progress("On-demand diff of " + f.config.name + " for " + missing.size() + " more value(s) of "
                        + String.join("+", columns) + ": " + res.rowsA + " vs " + res.rowsB + " rows, "
                        + (res.matchedWithDiffs + res.onlyInA + res.onlyInB) + " with differences ("
                        + (System.currentTimeMillis() - t0) + " ms)");
                if (job.status == ReconJob.Status.DONE) {
                    repo.saveResult(job.id, feedId, res);
                    fs.stored = true;
                    repo.saveMeta(job, node);
                }
                return true;
            } catch (IOException e) {
                throw new IllegalStateException("On-demand diff of " + f.config.name + " failed: " + e.getMessage(), e);
            }
        }
    }

    /**
     * Several servers may drill into the same job: merge the coverage another server persisted into ours, so the
     * next filtered diff includes its values (results stay one coherent union; work is not lost). True if it grew.
     */
    private boolean adoptStoredCoverage(ReconJob job, String feedId, ReconJob.FeedState fs) {
        try {
            ReconJob stored = repo.load(job.id);
            ReconJob.FeedState sf = stored == null ? null : stored.feeds.get(feedId);
            if (sf == null) return false;
            boolean grew = false;
            for (ReconJob.Coverage sc : sf.coverage) {
                ReconJob.Coverage mine = fs.coverage(sc.columns);
                if (mine == null) {
                    mine = new ReconJob.Coverage(sc.columns);
                    fs.coverage.add(mine);
                }
                synchronized (mine) { grew |= mine.values.addAll(sc.values); }
            }
            return grew;
        } catch (Exception e) {
            log.debug("Could not re-read stored coverage of {}/{}", job.id, feedId, e);
            return false;
        }
    }

    // ------------------------------------------------------------------ lookup
    public ReconJob get(String id) {
        ReconJob j = running.get(id);
        if (j == null) {
            j = known.get(id);
            if (j == null || !terminal(j)) j = loadFromStore(id);
        }
        if (j == null) throw new NoSuchElementException("Reconciliation " + id + " not found");
        if (j.status == ReconJob.Status.DONE) touch(j);
        return j;
    }

    private static boolean terminal(ReconJob j) {
        return j.status == ReconJob.Status.DONE || j.status == ReconJob.Status.FAILED;
    }

    private ReconJob loadFromStore(String id) {
        if (!com.recon.store.ResultStore.SAFE_ID.matcher(id).matches()) return null;
        try {
            ReconJob j = repo.load(id);
            if (j == null) return null;
            j.onDemand = this::ensureOnDemand;
            if (!terminal(j) && repo.heartbeat(id).isBefore(Instant.now().minus(staleAfter))) {
                j.status = ReconJob.Status.FAILED;
                j.error = "Interrupted: the server running this reconciliation stopped (last heartbeat " + repo.heartbeat(id) + "). Run it again.";
                j.message = j.error;
            }
            if (terminal(j)) known.put(id, j);
            return j;
        } catch (Exception e) {
            log.warn("Could not load reconciliation {} from {}", id, repo.store().location(), e);
            throw new IllegalStateException("Reconciliation " + id + " could not be loaded: " + e.getMessage(), e);
        }
    }

    /** Marks a job as recently used; drops the loaded results of the least recently used jobs beyond the cache size. */
    private void touch(ReconJob j) {
        List<ReconJob> drop = new ArrayList<>();
        synchronized (loaded) {
            loaded.put(j.id, j);
            Iterator<ReconJob> it = loaded.values().iterator();
            // evict by count, and by memory: wide feeds can make one loaded job several GB
            long budget = (long) (Runtime.getRuntime().maxMemory() * cacheMemoryFraction);
            long used = 0;
            for (ReconJob x : loaded.values()) used += x.estimatedBytes();
            while ((loaded.size() > cacheSize || used > budget) && it.hasNext()) {
                ReconJob old = it.next();
                if (old == j || running.containsKey(old.id) || old.loader == null) continue;
                used -= old.estimatedBytes();
                it.remove();
                drop.add(old);
            }
        }
        for (ReconJob old : drop) old.unload();
    }

    /** Jobs newest first: running here plus everything in the result store (metadata only). */
    public List<ReconJob> list() {
        Map<String, ReconJob> all = new HashMap<>(known);
        all.putAll(running);
        try {
            for (String id : repo.jobIds()) {
                ReconJob j = all.get(id);
                if (j == null || !terminal(j)) {
                    try {
                        ReconJob l = running.containsKey(id) ? running.get(id) : loadFromStore(id);
                        if (l != null) all.put(id, l);
                    } catch (RuntimeException e) {
                        log.debug("Skipping unreadable job {}", id, e);
                    }
                }
            }
        } catch (IOException e) {
            log.warn("Could not list {}", repo.store().location(), e);
        }
        List<ReconJob> l = new ArrayList<>(all.values());
        l.sort(Comparator.comparing((ReconJob j) -> j.created).reversed());
        return l.size() > listLimit ? l.subList(0, listLimit) : l;
    }

    public ReconJob done(String id) {
        ReconJob j = get(id);
        if (j.status != ReconJob.Status.DONE) throw new IllegalStateException("Reconciliation is " + j.status);
        return j;
    }

    /** Remove a finished job from memory and from the result store. */
    public void delete(String id) throws IOException {
        if (running.containsKey(id)) throw new IllegalStateException("Reconciliation " + id + " is still running");
        known.remove(id);
        synchronized (loaded) { loaded.remove(id); }
        repo.delete(id);
    }

    // ------------------------------------------------------------------ housekeeping
    private void persistQuietly(ReconJob job) {
        try {
            repo.saveMeta(job, node);
        } catch (Exception e) {
            log.warn("Could not write status of {} to {}", job.id, repo.store().location(), e);
        }
    }

    /** Running jobs re-write job.json periodically, so other nodes see progress and can detect a dead node. */
    private void heartbeat() {
        for (ReconJob j : running.values()) if (!terminal(j) && !finalizing.contains(j.id)) persistQuietly(j);
    }

    /** recon.result-retention-days: delete stored jobs finished longer ago than that. */
    void sweep() {
        if (retentionDays <= 0) return;
        Instant cutoff = Instant.now().minus(Duration.ofDays(retentionDays));
        try {
            for (String id : repo.jobIds()) {
                if (running.containsKey(id)) continue;
                try {
                    ReconJob j = repo.load(id);
                    Instant when = j == null ? null : (j.finished != null ? j.finished : j.created);
                    if (when != null && when.isBefore(cutoff) && terminal(j)) {
                        delete(id);
                        log.info("Deleted reconciliation {} (older than {} days)", id, retentionDays);
                    }
                } catch (Exception e) {
                    log.warn("Retention: could not check {}", id, e);
                }
            }
        } catch (IOException e) {
            log.warn("Retention sweep failed", e);
        }
    }

    @PreDestroy
    void stop() {
        pool.shutdownNow();
        timer.shutdownNow();
        hashing.shutdownNow();
    }
}
