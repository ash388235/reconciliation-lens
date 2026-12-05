package com.recon.engine;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** A named feed: file format, primary key and per-column compare rules. */
public class FeedConfig {
    public String name;
    /** Delimiter for text files: ",", "|", "\t", ";", any string, or "auto"/empty to detect. Ignored for Excel. */
    public String delimiter = "auto";
    /** Excel sheet name (empty = first sheet). */
    public String sheet;
    public String encoding = "UTF-8";
    /** Columns that together identify a record; used to join baseline (A) and test run (B). */
    public List<String> keyColumns = new ArrayList<>();
    /**
     * Key is not unique: rows sharing a key are consolidated into one row per key before comparing
     * (text columns -> set of distinct values, numeric columns -> sum/avg/min/max/set), plus a row_count column.
     */
    public boolean allowDuplicateKeys = false;
    /** Rule type for columns that have no explicit rule. */
    public ColumnRule.Type defaultType = ColumnRule.Type.TEXT;
    public double defaultTolerance = 0;
    public boolean trim = true;
    public boolean caseInsensitive = false;
    /** Columns never compared. */
    public List<String> ignoreColumns = new ArrayList<>();
    /** Per-column rules, by column name. */
    public Map<String, ColumnRule> columns = new LinkedHashMap<>();

    public ColumnRule ruleFor(String column) {
        if (ignoreColumns != null && ignoreColumns.contains(column)) return ColumnRule.of(ColumnRule.Type.IGNORE);
        ColumnRule r = columns == null ? null : columns.get(column);
        if (r != null) return r;
        ColumnRule d = ColumnRule.of(defaultType == null ? ColumnRule.Type.TEXT : defaultType);
        d.tolerance = defaultTolerance;
        d.trim = trim;
        d.caseInsensitive = caseInsensitive;
        return d;
    }
}
