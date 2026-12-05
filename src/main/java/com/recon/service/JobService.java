package com.recon.service;

import com.recon.engine.DiffRequest;
import com.recon.engine.DiffResult;
import com.recon.engine.EngineSettings;
import com.recon.engine.FeedConfig;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Runs reconciliations asynchronously and keeps the latest results in memory. */
@Service
public class JobService {
    private static final Logger log = LoggerFactory.getLogger(JobService.class);

    private final DiffRunner runner;
    private final UploadStore uploads;
    private final Path workDir;
    private final EngineSettings settings = new EngineSettings();
    private final int maxJobs;
    private final Map<String, ReconJob> jobs = Collections.synchronizedMap(new LinkedHashMap<>());
    private final ExecutorService pool = Executors.newFixedThreadPool(2);

    public JobService(DiffRunner runner, UploadStore uploads,
                      @Value("${recon.work-dir}") String workDir,
                      @Value("${recon.engine.partition-target-mb:32}") long partitionMb,
                      @Value("${recon.engine.threads:0}") int threads,
                      @Value("${recon.engine.max-detail-rows:1000000}") int maxDetail,
                      @Value("${recon.engine.max-equal-rows:200000}") int maxEqual,
                      @Value("${recon.max-jobs:20}") int maxJobs) {
        this.runner = runner;
        this.uploads = uploads;
        this.workDir = Path.of(workDir, "tmp").toAbsolutePath();
        settings.partitionTargetBytes = partitionMb * 1024 * 1024;
        settings.threads = threads;
        settings.maxDetailRows = maxDetail;
        settings.maxEqualRows = maxEqual;
        this.maxJobs = maxJobs;
    }

    public ReconJob submit(ReconSetup setup) {
        validate(setup);
        ReconJob job = new ReconJob(UUID.randomUUID().toString().substring(0, 8), setup);
        jobs.put(job.id, job);
        evict();
        pool.submit(() -> execute(job));
        return job;
    }

    private void validate(ReconSetup s) {
        s.normalise();
        if (s.feeds.isEmpty()) throw new IllegalArgumentException("Add at least one feed");
        Set<String> ids = new HashSet<>();
        for (ReconSetup.Feed f : s.feeds) {
            if (!ids.add(f.id)) throw new IllegalArgumentException("Two feeds have the id '" + f.id + "'. Give each feed a different name.");
            req(f.config, f.id);
            uploads.get(f.baseline);
            uploads.get(f.testrun);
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
        ReconSetup s = job.setup;
        try {
            int i = 0;
            for (ReconSetup.Feed f : s.feeds) {
                String label = "Feed " + (++i) + "/" + s.feeds.size() + " (" + f.config.name + ")";
                job.progress(label + ": starting");
                job.results.put(f.id, runner.run(request(f.config, f.baseline, f.testrun, groupings(s, f)), m -> job.progress(label + ": " + m)));
            }
            job.status = ReconJob.Status.DONE;
            job.progress("Done");
        } catch (Throwable e) {
            log.warn("Reconciliation {} failed", job.id, e);
            job.error = e.getMessage() == null ? e.toString() : e.getMessage();
            job.status = ReconJob.Status.FAILED;
            job.progress("Failed: " + job.error);
        } finally {
            job.finished = java.time.Instant.now();
        }
    }

    private DiffRequest request(FeedConfig cfg, String a, String b, Map<String, List<String>> groupings) {
        UploadStore.Upload ua = uploads.get(a), ub = uploads.get(b);
        DiffRequest r = new DiffRequest();
        r.config = cfg;
        r.baseline = ua.path();
        r.baselineName = ua.fileName();
        r.testrun = ub.path();
        r.testrunName = ub.fileName();
        r.groupings = new LinkedHashMap<>(groupings);
        r.workDir = workDir;
        r.settings = settings;
        return r;
    }

    public ReconJob get(String id) {
        ReconJob j = jobs.get(id);
        if (j == null) throw new NoSuchElementException("Reconciliation " + id + " not found");
        return j;
    }

    public List<ReconJob> list() {
        synchronized (jobs) {
            List<ReconJob> l = new ArrayList<>(jobs.values());
            Collections.reverse(l);
            return l;
        }
    }

    public ReconJob done(String id) {
        ReconJob j = get(id);
        if (j.status != ReconJob.Status.DONE) throw new IllegalStateException("Reconciliation is " + j.status);
        return j;
    }

    private void evict() {
        synchronized (jobs) {
            Iterator<ReconJob> it = jobs.values().iterator();
            while (jobs.size() > maxJobs && it.hasNext()) {
                ReconJob j = it.next();
                if (j.status == ReconJob.Status.DONE || j.status == ReconJob.Status.FAILED) it.remove();
            }
        }
    }

    @PreDestroy
    void stop() { pool.shutdownNow(); }
}
