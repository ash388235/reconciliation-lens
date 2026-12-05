package com.recon.engine;

import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * How one column is compared. Every field is optional in JSON; nullable fields fall back to the feed-level setting
 * of the same name in {@link FeedConfig} (so a feed can say "decimal comma everywhere" and one column can differ).
 */
public class ColumnRule {
    /**
     * TEXT: string compare (trim / case options). NUMERIC: parsed decimal with tolerances. DATE / DATETIME: parsed with
     * {@link #dateFormats}, tolerance in days / seconds. BOOLEAN: true/false tokens. IGNORE: not compared.
     */
    public enum Type { TEXT, NUMERIC, DATE, DATETIME, BOOLEAN, IGNORE }

    /** How rows sharing a key are consolidated when the feed allows duplicate keys. */
    public enum Aggregate { AUTO, SUM, AVG, MIN, MAX, SET, FIRST }

    /** With both an absolute and a percentage tolerance: ANY = within either one (default), ALL = within both. */
    public enum ToleranceMode { ANY, ALL }

    /** What the percentage tolerance is measured against: the baseline value (default) or max(|A|, |B|). */
    public enum PctBase { BASELINE, MAX }

    /** Rounding used by {@link #round}. */
    public enum Rounding { HALF_UP, HALF_EVEN, DOWN }

    /** Column totals: SUM (sum every row), NONE (no totals, e.g. ratios and percentages). */
    public enum Rollup { SUM, NONE }

    public Type type = Type.TEXT;
    /** NUMERIC: absolute tolerance (0 = exact). DATE: tolerance in days. DATETIME: tolerance in seconds. */
    public double tolerance = 0;
    /** Numeric: optional relative tolerance in percent (e.g. 0.5 = 0.5%), see {@link #tolerancePctBase}. */
    public Double tolerancePct;
    /** Numeric: compare only the whole-number part (decimals truncated). */
    public boolean ignoreDecimals;
    /** Numeric: round both sides to this many decimals before comparing, using {@link #roundingMode}. */
    public Integer round;
    /** Text: case-insensitive compare (also makes value-map lookups case-insensitive). */
    public boolean caseInsensitive;
    /** Text: trim leading/trailing spaces before comparing. */
    public boolean trim = true;
    /** Only used when the feed allows duplicate keys. AUTO = SUM for numeric, SET otherwise. */
    public Aggregate aggregate = Aggregate.AUTO;

    // ---- numeric parsing / semantics (null = use the feed setting)
    /** "." or ",". */
    public String decimalSeparator;
    /** ",", ".", " ", "'", "" / "none", or "auto" (= "," with decimal ".", "." with decimal ","). */
    public String thousandsSeparator;
    /** Tokens read as null (case-insensitive). Blank is always null. */
    public List<String> nullTokens;
    /** Treat null (blank or a null token) as 0 when the other side has a number. */
    public Boolean nullAsZero;
    /** "(12.5)" means -12.5. */
    public Boolean parenthesesNegative;
    /** A trailing "%" is allowed and ignored ("5%" reads as 5). */
    public Boolean allowPercent;
    public ToleranceMode toleranceMode;
    public PctBase tolerancePctBase;
    public Rounding roundingMode;
    /** Totals for this column. Null = SUM, except names ending in pct / ratio / rate, which default to NONE. */
    public Rollup rollup;

    // ---- DATE / DATETIME
    /** Input formats (java.time patterns, e.g. "yyyy-MM-dd", "dd/MM/yyyy", "dd-MMM-yyyy HH:mm:ss"), tried in order. */
    public List<String> dateFormats;
    /** Formats for the baseline (A) / test run (B) only; override {@link #dateFormats} for that side. */
    public List<String> dateFormatsA, dateFormatsB;

    // ---- BOOLEAN
    /** Case-insensitive. Defaults: Y, YES, TRUE, T, 1 and N, NO, FALSE, F, 0. */
    public List<String> trueTokens, falseTokens;

    // ---- value maps (applied before comparing, to the trimmed value)
    /** Applied to both sides, e.g. {"AA-": "AA"}. */
    public Map<String, String> valueMap;
    /** Applied to the baseline (A) / test run (B) only, before {@link #valueMap}. */
    public Map<String, String> valueMapA, valueMapB;

    public ColumnRule() {}

    public boolean typedColumn() {
        return type == Type.NUMERIC || type == Type.DATE || type == Type.DATETIME || type == Type.BOOLEAN;
    }

    public Aggregate effectiveAggregate() {
        if (aggregate == null || aggregate == Aggregate.AUTO) return type == Type.NUMERIC ? Aggregate.SUM : Aggregate.SET;
        if (type != Type.NUMERIC && aggregate != Aggregate.SET && aggregate != Aggregate.FIRST) return Aggregate.SET;
        return aggregate;
    }

    /** Effective rollup for a column of this rule (only numeric columns have totals). */
    public Rollup effectiveRollup(String column) {
        if (type != Type.NUMERIC) return Rollup.NONE;
        if (rollup != null) return rollup;
        // an averaged / min / max value per key has no meaningful total over rows
        if (aggregate == Aggregate.AVG || aggregate == Aggregate.MIN || aggregate == Aggregate.MAX) return Rollup.NONE;
        return isRatioName(column) ? Rollup.NONE : Rollup.SUM;
    }

    static boolean isRatioName(String column) {
        if (column == null) return false;
        String c = column.toLowerCase(Locale.ROOT);
        return c.endsWith("pct") || c.endsWith("percent") || c.endsWith("ratio") || c.endsWith("rate");
    }

    public static ColumnRule of(Type t) {
        ColumnRule r = new ColumnRule();
        r.type = t;
        return r;
    }

    /** Short rule text with feed defaults resolved. */
    public String describe() {
        return describe(null, null);
    }

    public String describe(FeedConfig feed, String column) {
        return new CellComparer(feed == null ? new FeedConfig() : feed, this, column).describe();
    }
}
