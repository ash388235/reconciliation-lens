package com.recon.engine;

import java.nio.file.Path;
import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Everything the engine needs for one diff. Serializable shape, so a remote worker can receive it as-is. */
public class DiffRequest {
    public FeedConfig config;
    public Path baseline;
    public String baselineName;
    public Path testrun;
    public String testrunName;
    /**
     * Optional named groupings: columns used to group rows for drill-down (e.g. "portfolio" -> [portfolio_id] on a
     * trade feed, or "collateral" -> [collateral_id]). Each grouping gets per-group counts and totals, and every
     * detail row records its group value, so rows can be found from a linked feed's row.
     */
    public Map<String, List<String>> groupings = new LinkedHashMap<>();
    /** Scratch folder for partition files. */
    public Path workDir;
    public EngineSettings settings = new EngineSettings();

    /**
     * Optional row filter (on-demand diffs of linked data). Null = diff every row. Otherwise a key is diffed when a
     * row with that key, on either side, matches ANY filter. An empty list (or filters with no values) diffs nothing
     * and only reads the headers, which gives an empty result with the full column layout.
     */
    public List<KeyFilter> filters;

    /**
     * Optional: receives every partition file (side "a" or "b") after it has been diffed and before it is deleted,
     * e.g. to keep it as a source-row index. Called from diff threads, possibly concurrently.
     */
    public PartitionSink partitionSink;

    /** Rows whose values of {@code columns} (trimmed, joined by DiffResult.SEP) are one of {@code values}. */
    public static class KeyFilter {
        public List<String> columns;
        public Set<String> values = new LinkedHashSet<>();

        public KeyFilter() {}

        public KeyFilter(List<String> columns, Set<String> values) {
            this.columns = columns;
            this.values = values;
        }
    }

    @FunctionalInterface
    public interface PartitionSink {
        void accept(String side, int partition, java.nio.file.Path file) throws IOException;
    }
}
