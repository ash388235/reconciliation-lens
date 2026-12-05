package com.recon.engine;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** A named feed: file format, primary key and per-column compare rules. */
public class FeedConfig {
    public static final List<String> DEFAULT_NULL_TOKENS = List.of("NULL", "N/A", "NaN");

    public String name;
    /** Delimiter for text files: ",", "|", "\t", ";", any string, or "auto"/empty to detect. Ignored for Excel. */
    public String delimiter = "auto";
    /** Excel sheet name (empty = first sheet). */
    public String sheet;
    /**
     * Text file encoding: "auto" (UTF-8/UTF-16 byte-order mark, else UTF-8 if the file is valid UTF-8, else
     * windows-1252), or any Java charset name: "UTF-8", "ISO-8859-1", "windows-1252", "UTF-16"...
     */
    public String encoding = "auto";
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

    // ---- feed-wide numeric semantics (each can be overridden per column in ColumnRule)
    /** "." (default) or ",". */
    public String decimalSeparator = ".";
    /** ",", ".", " ", "'", "" / "none", or null / "auto" (= "," with decimal ".", "." with decimal ","). */
    public String thousandsSeparator;
    /** Tokens read as null, case-insensitive. Blank is always null. */
    public List<String> nullTokens = new ArrayList<>(DEFAULT_NULL_TOKENS);
    /** Null vs 0: false (default) = mismatch; true = null counts as 0. */
    public boolean nullAsZero = false;
    public boolean parenthesesNegative = true;
    public boolean allowPercent = true;
    public ColumnRule.ToleranceMode toleranceMode = ColumnRule.ToleranceMode.ANY;
    public ColumnRule.PctBase tolerancePctBase = ColumnRule.PctBase.BASELINE;
    public ColumnRule.Rounding roundingMode = ColumnRule.Rounding.HALF_UP;
    /** Default input formats for DATE / DATETIME columns; null = ISO (yyyy-MM-dd, yyyyMMdd, yyyy/MM/dd, dd-MMM-yyyy). */
    public List<String> dateFormats;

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
