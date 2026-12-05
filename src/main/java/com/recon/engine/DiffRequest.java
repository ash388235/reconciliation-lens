package com.recon.engine;

import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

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
}
