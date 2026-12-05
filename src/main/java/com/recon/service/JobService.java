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
    private final ExecutorService pool;
    private final int maxConcurrent;
    /** Queued / running jobs of this node, to cancel them. */
    private final Map<String, Future<?>> futures = new ConcurrentHashMap<>();
    /** This process holds the work-dir lock: it is the only server using the work dir, so its tmp is ours alone. */
    private final boolean ownsWorkDir;
    private final boolean cliMode;
    private final Instant startedAt = Instant.now();
    private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "recon-housekeeping");
        t.setDaemon(true);
        return t;
    });

    /** Without the concurrency / node settings (tests): 2 concurrent jobs, derived node id, server mode. */
    public JobService(DiffRunner runner, UploadStore uploads, SourceResolver sources, JobRepository repo, String workDir,
                      long partitionMb, int threads, int maxDetail, int maxEqual, double detailFraction, int maxJobs,
                      int cacheSize, double cacheMemoryFraction, int listLimit, String sourceIndex, long staleSeconds, int retentionDays) {
        this(runner, uploads, sources, repo, workDir, partitionMb, threads, maxDetail, maxEqual, detailFraction, maxJobs, cacheSize,
                cacheMemoryFraction, listLimit, sourceIndex, staleSeconds, retentionDays, 2, "", false);
    }

    @org.springframework.beans.factory.annotation.Autowired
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
                      @Value("${recon.result-retention-days:0}") int retentionDays,
                      @Value("${recon.max-concurrent-jobs:2}") int maxConcurrent,
                      @Value("${recon.node-id:}") String nodeId,
                      @Value("${recon.cli:false}") boolean cliMode) {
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
        this.maxConcurrent = Math.max(1, maxConcurrent);
        this.pool = Executors.newFixedThreadPool(this.maxConcurrent, r -> {
            Thread t = new Thread(r, "recon-job");
            t.setDaemon(true);
            return t;
        });
        this.cliMode = cliMode;
        Path root = Path.of(workDir).toAbsolutePath();
        this.ownsWorkDir = lockWorkDir(root);
        // a stable node id (same work dir and host = same node after a restart), so jobs this node left QUEUED /
        // RUNNING are recognised as its own at startup; a second process on the same work dir gets a random one
        this.node = nodeId != null && !nodeId.isBlank() ? nodeId.trim() : ownsWorkDir ? stableNodeName(root) : nodeName();
        if (ownsWorkDir && !cliMode) cleanScratch();
        long beat = Math.max(5, staleAfter.toSeconds() / 4);
        timer.scheduleAtFixedRate(this::heartbeat, beat, beat, TimeUnit.SECONDS);
        if (retentionDays > 0) timer.scheduleAtFixedRate(this::sweep, 1, 24 * 60, TimeUnit.MINUTES);
    }

    /** Holds an exclusive lock on <work-dir>/node.lock for the life of the process; false if another process has it. */
    private static boolean lockWorkDir(Path root) {
        try {
            java.nio.file.Files.createDirectories(root);
            java.nio.channels.FileChannel ch = java.nio.channels.FileChannel.open(root.resolve("node.lock"),
                    java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.WRITE);
            java.nio.channels.FileLock lock = ch.tryLock();
            if (lock == null) { ch.close(); return false; }
            WORK_DIR_LOCKS.add(lock);                       // keep it (and its channel) alive until the JVM exits
            return true;
        } catch (Exception e) {
            log.debug("Could not lock work dir {}", root, e);
            return false;
        }
    }

    private static final List<java.nio.channels.FileLock> WORK_DIR_LOCKS = new CopyOnWriteArrayList<>();

    private static String stableNodeName(Path root) {
        String h;
        try { h = InetAddress.getLocalHost().getHostName(); } catch (Exception e) { h = "node"; }
        return h + "-" + String.format("%08x", root.toString().hashCode());
    }

    /** Partition scratch left behind by runs that died with the previous process (only when this process owns the work dir). */
    private void cleanScratch() {
        if (!java.nio.file.Files.isDirectory(workDir)) return;
        try (var list = java.nio.file.Files.list(workDir)) {
            for (Path p : list.toList()) {
                try {
                    deleteTree(p);
                    log.info("Removed orphan scratch {}", p);
                } catch (IOException e) {
                    log.warn("Could not remove orphan scratch {}", p, e);
                }
            }
        } catch (IOException e) {
            log.warn("Could not list {}", workDir, e);
        }
    }

    private static void deleteTree(Path p) throws IOException {
        if (java.nio.file.Files.isDirectory(p, java.nio.file.LinkOption.NOFOLLOW_LINKS))
            try (var s = java.nio.file.Files.list(p)) { for (Path c : s.toList()) deleteTree(c); }
        java.nio.file.Files.deleteIfExists(p);
    }

    public String node() { return node; }

    public int maxConcurrentJobs() { return maxConcurrent; }

    private static String nodeName() {
        String h;
        try { h = InetAddress.getLocalHost().getHostName(); } catch (Exception e) { h = "node"; }
        return h + "-" + UUID.randomUUID().toString().substring(0, 4);
    }

    public JobRepository repository() { return repo; }

    // ------------------------------------------------------------------ submit / run
    public ReconJob submit(ReconSetup setup) { return submit(setup, "anonymous"); }

    /** Start a reconciliation; user is recorded as runBy (audit trail, four-eyes sign-off). */
    public ReconJob submit(ReconSetup setup, String user) { return submit(setup, user, List.of()); }

    /** identities: every name behind the run (CLI: --user, OS user, CI user); four-eyes treats each as the runner. */
    public ReconJob submit(ReconSetup setup, String user, List<String> identities) {
        validate(setup);
        ReconJob job = new ReconJob(UUID.randomUUID().toString().substring(0, 8), setup);
        job.runBy = user == null || user.isBlank() ? "anonymous" : user;
        if (identities != null) job.runIdentities.addAll(identities);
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
        enqueue(job);
        return job;
    }

    private void enqueue(ReconJob job) {
        futures.put(job.id, pool.submit(() -> {
            try { execute(job); } finally { futures.remove(job.id); }
        }));
    }

    /** Run the setup of a finished, failed or cancelled job again as a new job. */
    public ReconJob rerun(String id, String user) {
        ReconJob old = get(id);
        if (!old.terminal()) throw new IllegalStateException("Reconciliation " + id + " is still " + old.status);
        ReconSetup copy = repo.copySetup(old.setup);
        requireReusableSources(old, copy);
        return submit(copy, user);
    }

    /**
     * Fails with a clear message when an input of setup (taken from job) cannot be read again: a local file that a
     * CLI run registered under a temporary upload id (outside the uploads folder and recon.input-root), or an upload
     * that is no longer on this server. Server paths and S3 locations are not checked here.
     */
    public void requireReusableSources(ReconJob job, ReconSetup setup) {
        for (ReconSetup.Feed f : setup.feeds) {
            ReconJob.FeedState fs = job == null ? null : job.feeds.get(f.id);
            reusable(f, "baseline", f.baseline, fs == null ? null : fs.baseline);
            reusable(f, "test run", f.testrun, fs == null ? null : fs.testrun);
        }
    }

    private void reusable(ReconSetup.Feed f, String side, String ref, ReconJob.SourceInfo recorded) {
        if (ref == null || ref.isBlank() || SourceResolver.isS3(ref) || SourceResolver.isPath(ref) || ref.contains("{")) return;
        String location = recorded != null && ref.equals(recorded.ref) ? recorded.location : null;
        boolean found = true;
        try {
            location = uploads.get(ref).location();
        } catch (NoSuchElementException e) {
            found = false;
        }
        boolean cliLocal = location != null && location.startsWith("file:") && !uploads.isAllowedLocal(Path.of(location.substring(5)));
        String name = f.config != null && f.config.name != null ? f.config.name : f.id;
        if (cliLocal)
            throw new IllegalArgumentException("Feed " + name + " " + side + " (" + location.substring(5) + "): this input was a local file "
                    + "uploaded by the CLI; give a server path (under recon.input-root) or S3 location");
        if (!found)
            throw new IllegalArgumentException("Feed " + name + " " + side + ": upload " + ref + " is no longer on this server; "
                    + "give a server path or S3 location");
    }

    /**
     * Cancel a queued or running job (who: the user; mayCancelAny: ADMIN, else only own jobs). A queued job is removed
     * from the queue; a running one is interrupted and stops at its next step. Both end as CANCELLED.
     */
    public ReconJob cancel(String id, String who, boolean mayCancelAny) {
        ReconJob j = running.get(id);
        if (j == null) {
            ReconJob other = get(id);
            if (other.terminal()) throw new IllegalStateException("Reconciliation " + id + " is already " + other.status);
            throw new IllegalStateException("Reconciliation " + id + " runs on another server (" + repo.node(id) + "); cancel it there");
        }
        if (!mayCancelAny && !j.ranBy(who))
            throw new com.recon.security.ForbiddenException("Only the user who started reconciliation " + id + " (" + j.runBy + ") or an ADMIN can cancel it");
        if (j.terminal() || finalizing.contains(id)) throw new IllegalStateException("Reconciliation " + id + " is already " + j.status);
        j.cancelRequested = true;
        j.cancelledBy = who;
        Future<?> f = futures.get(id);
        boolean neverStarted = j.status == ReconJob.Status.QUEUED && f != null && f.cancel(false);
        if (neverStarted) {
            futures.remove(id);
            finishCancelled(j);
        } else if (f != null) {
            f.cancel(true);                                  // interrupts the diff; execute() records CANCELLED
        }
        return j;
    }

    private void finishCancelled(ReconJob job) {
        job.error = "Cancelled by " + job.cancelledBy;
        job.progress(job.error);
        job.finished = Instant.now();
        try {
            finalizing.add(job.id);
            repo.saveMeta(job, node, ReconJob.Status.CANCELLED);
        } catch (Exception e) {
            log.warn("Could not save cancelled reconciliation {}", job.id, e);
        } finally {
            job.status = ReconJob.Status.CANCELLED;
            running.remove(job.id);
            finalizing.remove(job.id);
        }
        for (JobListener l : listeners) {
            try { l.finished(job); } catch (RuntimeException e) { log.warn("Job listener failed for {}", job.id, e); }
        }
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
        if (job.cancelRequested) { finishCancelled(job); return; }
        job.status = ReconJob.Status.RUNNING;
        job.started = Instant.now();
        ReconSetup s = job.setup;
        List<Future<?>> hashes = new ArrayList<>();
        ReconJob.Status outcome = ReconJob.Status.FAILED;
        try {
            int i = 0;
            for (ReconSetup.Feed f : s.feeds) {
                checkCancel(job);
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
                DiffResult res = runner.run(r, m -> { checkCancel(job); job.progress(label + ": " + m); });
                checkCancel(job);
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
            if (job.cancelRequested) {
                Thread.interrupted();                        // clear the interrupt of the cancel before saving
                job.error = "Cancelled by " + job.cancelledBy;
                outcome = ReconJob.Status.CANCELLED;
                job.progress(job.error);
            } else {
                log.warn("Reconciliation {} failed", job.id, e);
                job.error = e.getMessage() == null ? e.toString() : e.getMessage();
                outcome = ReconJob.Status.FAILED;
                job.progress("Failed: " + job.error);
            }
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

    private static void checkCancel(ReconJob job) {
        if (job.cancelRequested) throw new CancellationException("Cancelled by " + job.cancelledBy);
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

    private static boolean terminal(ReconJob j) { return j.terminal(); }

    private ReconJob loadFromStore(String id) {
        if (!com.recon.store.ResultStore.SAFE_ID.matcher(id).matches()) return null;
        try {
            ReconJob j = repo.load(id);
            if (j == null) return null;
            j.onDemand = this::ensureOnDemand;
            if (!terminal(j) && !running.containsKey(id) && repo.heartbeat(id).isBefore(Instant.now().minus(staleAfter))) {
                // the node running it died: record it as failed (once), so it never shows RUNNING / QUEUED forever
                markInterrupted(j, "Interrupted: the server running this reconciliation stopped (last heartbeat "
                        + repo.heartbeat(id) + ") — run again");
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

    // ------------------------------------------------------------------ restart recovery
    public static final String INTERRUPTED = "Interrupted (server restarted) — run again";

    /** Persist a job that will never finish as FAILED, with the reason. */
    private void markInterrupted(ReconJob j, String why) {
        j.status = ReconJob.Status.FAILED;
        j.error = why;
        j.progress(why);
        if (j.finished == null) j.finished = Instant.now();
        try {
            repo.saveMeta(j, node, ReconJob.Status.FAILED);
        } catch (Exception e) {
            log.warn("Could not record interrupted reconciliation {}", j.id, e);
        }
        for (JobListener l : listeners) {
            try { l.finished(j); } catch (RuntimeException e) { log.warn("Job listener failed for {}", j.id, e); }
        }
    }

    @org.springframework.context.event.EventListener(org.springframework.boot.context.event.ApplicationReadyEvent.class)
    public void onReady() {
        if (cliMode) return;               // a CLI run must not adopt (and then abandon) other jobs
        recover();
    }

    /**
     * Startup: jobs left QUEUED / RUNNING by this node before it restarted (or by any node whose heartbeat is stale).
     * A QUEUED job never started: it is queued again when its inputs are still there. A RUNNING job is marked FAILED
     * ("Interrupted (server restarted) — run again"); the UI offers Run again. Returns {requeued, failed}.
     */
    public int[] recover() {
        int requeued = 0, failed = 0;
        List<String> ids;
        try { ids = repo.jobIds(); } catch (IOException e) { log.warn("Recovery: could not list jobs", e); return new int[]{0, 0}; }
        for (String id : ids) {
            if (running.containsKey(id)) continue;
            ReconJob j;
            try { j = repo.load(id); } catch (Exception e) { log.debug("Recovery: skipping {}", id, e); continue; }
            if (j == null || j.terminal()) continue;
            boolean mine = node.equals(repo.node(id));
            boolean stale = repo.heartbeat(id).isBefore(Instant.now().minus(staleAfter));
            if (!mine && !stale) continue;                   // another live server runs it
            if (j.status == ReconJob.Status.QUEUED && inputsAvailable(j) && claim(j, mine)) {
                ReconJob q = new ReconJob(j.id, j.setup);
                q.created = j.created;
                q.runBy = j.runBy;
                q.runIdentities.addAll(j.runIdentities);
                q.appVersion = AppVersion.version();
                q.onDemand = this::ensureOnDemand;
                for (ReconSetup.Feed f : q.setup.feeds) q.feedState(f.id).onDemand = f.onDemand;
                q.progress("Queued again after a server restart");
                running.put(q.id, q);
                known.put(q.id, q);
                persistQuietly(q);
                enqueue(q);
                requeued++;
                log.info("Re-queued reconciliation {} after a restart", id);
            } else {
                j.onDemand = this::ensureOnDemand;
                markInterrupted(j, j.status == ReconJob.Status.QUEUED ? INTERRUPTED + " (its input files are no longer available)" : INTERRUPTED);
                known.put(id, j);
                failed++;
                log.info("Reconciliation {} was interrupted by a restart: marked FAILED", id);
            }
        }
        return new int[]{requeued, failed};
    }

    private boolean inputsAvailable(ReconJob j) {
        try {
            for (ReconSetup.Feed f : j.setup.feeds) {
                for (String ref : List.of(f.baseline, f.testrun)) {
                    checkRef(ref);
                    if (!SourceResolver.isS3(ref)) sources.resolve(ref);
                }
            }
            return true;
        } catch (Exception e) {
            log.info("Reconciliation {}: inputs no longer available ({})", j.id, e.getMessage());
            return false;
        }
    }

    /**
     * Take over a job of a dead node: write it with this node's id and check after a moment that no other node did
     * the same (two servers restarting together). Own jobs need no claim.
     */
    private boolean claim(ReconJob j, boolean mine) {
        if (mine) return true;
        try {
            repo.saveMeta(j, node, j.status);
            Thread.sleep(1500);
            ReconJob again = repo.load(j.id);
            return again != null && node.equals(repo.node(j.id));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        } catch (Exception e) {
            return false;
        }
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
