package com.recon.service;

import com.recon.engine.DiffRequest;
import com.recon.engine.DiffResult;
import com.recon.engine.DiffResultCodec;
import com.recon.store.ResultStore;
import org.springframework.stereotype.Service;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

import java.io.*;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.zip.Deflater;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/**
 * Saves and restores jobs in the {@link ResultStore}:
 * <pre>
 *   &lt;jobId&gt;/job.json                  setup, status, log, per-feed state (sources, partitions, on-demand coverage)
 *   &lt;jobId&gt;/results/&lt;feed&gt;.diff.gz      DiffResult (DiffResultCodec)
 *   &lt;jobId&gt;/src/&lt;feed&gt;/{a,b}-&lt;p&gt;.bin.gz key-hash partitions of the raw inputs (source-row index)
 * </pre>
 * job.json is written last when a job completes, so a DONE job always has complete results.
 */
@Service
public class JobRepository {
    public static final String META = "job.json";

    private final ResultStore store;
    private final JsonMapper json;
    private final Map<String, Object> locks = new ConcurrentHashMap<>();

    public JobRepository(ResultStore store, JsonMapper json) {
        this.store = store;
        this.json = json.rebuild().disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES).build();
    }

    public ResultStore store() { return store; }

    /** Serialised form of a job's metadata (everything except the diff results). */
    public static class JobMeta {
        public int version = 1;
        public String id;
        public String name;
        public String status;
        public String message;
        public String error;
        public String created;
        public String finished;
        /** Last time the node running the job wrote progress; used to detect jobs orphaned by a dead node. */
        public String heartbeat;
        public String node;
        public String runBy;
        public List<String> runIdentities;
        public String cancelledBy;
        public String appVersion;
        public String started;
        public ReconSetup setup;
        public List<String> log;
        public Map<String, ReconJob.FeedState> feeds;
    }

    /** Deep copy of a setup (to run it again as a new job). */
    public ReconSetup copySetup(ReconSetup s) {
        return json.readValue(json.writeValueAsBytes(s), ReconSetup.class);
    }

    static String resultName(String feedId) { return "results/" + feedId + ".diff.gz"; }

    static String partitionName(String feedId, String side, int p) { return "src/" + feedId + "/" + side + "-" + p + ".bin.gz"; }

    // ------------------------------------------------------------------ write
    public void saveMeta(ReconJob job, String node) throws IOException { saveMeta(job, node, job.status); }

    /** Writes job.json with the given status (used to persist the final status before it is visible in memory). */
    public void saveMeta(ReconJob job, String node, ReconJob.Status status) throws IOException {
        JobMeta m = new JobMeta();
        m.id = job.id;
        m.name = job.setup.name;
        m.status = status.name();
        m.message = job.message;
        m.error = job.error;
        m.created = job.created.toString();
        m.finished = job.finished == null ? null : job.finished.toString();
        m.heartbeat = Instant.now().toString();
        m.node = node;
        m.runBy = job.runBy;
        m.runIdentities = job.runIdentities.isEmpty() ? null : new ArrayList<>(job.runIdentities);
        m.cancelledBy = job.cancelledBy;
        m.appVersion = job.appVersion;
        m.started = job.started == null ? null : job.started.toString();
        m.setup = job.setup;
        m.log = job.logCopy();
        m.feeds = new LinkedHashMap<>();
        for (ReconSetup.Feed f : job.setup.feeds) {
            ReconJob.FeedState fs = job.feeds.get(f.id);
            if (fs != null) m.feeds.put(f.id, copy(fs));
        }
        byte[] bytes = json.writeValueAsBytes(m);
        synchronized (locks.computeIfAbsent(job.id, k -> new Object())) {
            boolean terminal = status == ReconJob.Status.DONE || status == ReconJob.Status.FAILED || status == ReconJob.Status.CANCELLED;
            if (!terminal && job.finished != null) return;      // a late heartbeat must not overwrite the final state
            try (OutputStream o = store.create(job.id, META)) {
                o.write(bytes);
            }
        }
    }

    private static ReconJob.FeedState copy(ReconJob.FeedState fs) {
        ReconJob.FeedState c = new ReconJob.FeedState();
        c.status = fs.status; c.onDemand = fs.onDemand; c.baseline = fs.baseline; c.testrun = fs.testrun;
        c.partitions = fs.partitions; c.sourceIndex = fs.sourceIndex; c.stored = fs.stored;
        for (ReconJob.Coverage cv : fs.coverage) {
            ReconJob.Coverage x = new ReconJob.Coverage(cv.columns);
            synchronized (cv) { x.values.addAll(cv.values); }
            c.coverage.add(x);
        }
        return c;
    }

    public void saveResult(String jobId, String feedId, DiffResult r) throws IOException {
        try (OutputStream o = store.create(jobId, resultName(feedId))) {
            DiffResultCodec.write(r, o);
        }
    }

    /** Keeps the engine's partition files (raw input rows by key hash) as the job's source-row index. */
    public DiffRequest.PartitionSink partitionSink(String jobId, String feedId) {
        return (side, p, file) -> {
            try (OutputStream o = new FastGzip(store.create(jobId, partitionName(feedId, side, p)))) {
                Files.copy(file, o);
            }
        };
    }

    private static final class FastGzip extends GZIPOutputStream {
        FastGzip(OutputStream o) throws IOException {
            super(o, 1 << 16);
            def.setLevel(Deflater.BEST_SPEED);
        }
    }

    // ------------------------------------------------------------------ read
    /** Job metadata only (results load lazily through the returned job's loader). Null if absent. */
    public ReconJob load(String jobId) throws IOException {
        JobMeta m;
        try (InputStream in = store.open(jobId, META)) {
            m = json.readValue(in, JobMeta.class);
        } catch (NoSuchFileException e) {
            return null;
        }
        ReconJob j = new ReconJob(m.id, m.setup);
        j.created = m.created == null ? Instant.EPOCH : Instant.parse(m.created);
        j.finished = m.finished == null ? null : Instant.parse(m.finished);
        j.status = m.status == null ? ReconJob.Status.FAILED : ReconJob.Status.valueOf(m.status);
        j.message = m.message;
        j.error = m.error;
        j.runBy = m.runBy;
        if (m.runIdentities != null) j.runIdentities.addAll(m.runIdentities);
        j.cancelledBy = m.cancelledBy;
        j.appVersion = m.appVersion;
        j.started = m.started == null ? null : Instant.parse(m.started);
        if (m.log != null) j.log.addAll(m.log);
        if (m.feeds != null) j.feeds.putAll(m.feeds);
        j.loader = this::loadResult;
        heartbeats.put(j.id, m.heartbeat == null ? Instant.EPOCH : Instant.parse(m.heartbeat));
        nodes.put(j.id, m.node == null ? "" : m.node);
        return j;
    }

    private final Map<String, Instant> heartbeats = new ConcurrentHashMap<>();
    private final Map<String, String> nodes = new ConcurrentHashMap<>();

    /** Node that last wrote job.json of a job (from the last load). */
    public String node(String jobId) { return nodes.getOrDefault(jobId, ""); }

    /** Heartbeat recorded in the last loaded job.json of a job. */
    public Instant heartbeat(String jobId) { return heartbeats.getOrDefault(jobId, Instant.EPOCH); }

    public DiffResult loadResult(ReconJob job, String feedId) {
        try (InputStream in = store.open(job.id, resultName(feedId))) {
            return DiffResultCodec.read(in);
        } catch (NoSuchFileException e) {
            return null;
        } catch (IOException e) {
            throw new UncheckedIOException("Could not load stored result of " + feedId + " in " + job.id + ": " + e.getMessage(), e);
        }
    }

    /** One gzip'd source partition (raw rows); caller closes. */
    public InputStream openPartition(String jobId, String feedId, String side, int p) throws IOException {
        return new GZIPInputStream(store.open(jobId, partitionName(feedId, side, p)), 1 << 16);
    }

    /** Job ids in the store (reserved areas such as _audit and _templates excluded). */
    public List<String> jobIds() throws IOException {
        return store.jobIds().stream().filter(id -> !ResultStore.isReserved(id)).toList();
    }

    public void delete(String jobId) throws IOException {
        store.deleteJob(jobId);
        heartbeats.remove(jobId);
    }
}
