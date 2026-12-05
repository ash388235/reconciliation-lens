package com.recon.service;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.recon.engine.DiffResult;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

public class ReconJob {
    public enum Status { QUEUED, RUNNING, DONE, FAILED }

    public String id;
    public ReconSetup setup;
    public Instant created = Instant.now();
    public volatile Instant finished;
    public volatile Status status = Status.QUEUED;
    public volatile String message = "Queued";
    public volatile String error;
    public final List<String> log = new ArrayList<>();
    /** Diff result per feed id, in setup order. */
    public final Map<String, DiffResult> results = new LinkedHashMap<>();

    @JsonIgnore
    private final transient Map<String, ResultIndex> indexes = new ConcurrentHashMap<>();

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

    public DiffResult result(String feedId) { return results.get(feedId); }

    public ResultIndex index(String feedId) {
        DiffResult r = results.get(feedId);
        if (r == null) return null;
        return indexes.computeIfAbsent(feedId, k -> new ResultIndex(r));
    }
}
