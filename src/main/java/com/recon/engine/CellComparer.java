package com.recon.engine;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.time.LocalDateTime;

/**
 * Compares two cell values according to a ColumnRule, with the feed's defaults resolved. Thread-safe.
 *
 * Typed columns (numeric, date, datetime, boolean): both values are parsed; null == null; null vs value is a mismatch
 * unless {@code nullAsZero} (numeric); a value that does not parse matches only a textually identical value.
 */
public final class CellComparer {
    private final ColumnRule rule;
    private final ColumnRule.Type type;
    final ColumnSpec specA, specB;
    private final boolean sameReading;     // equal raw text => equal (no side-specific reading)
    private final BigDecimal tol;
    private final BigDecimal tolPct;
    private final boolean all;             // ALL: within abs AND pct (when both are set)
    private final boolean pctMax;
    private final RoundingMode rounding;
    private final boolean nullAsZero;
    private final long tolDays;
    private final long tolNanos;
    private final boolean trim, ci, textMaps;

    /** Rule with default feed settings. */
    public CellComparer(ColumnRule rule) {
        this(new FeedConfig(), rule, null);
    }

    public CellComparer(FeedConfig feed, ColumnRule rule, String column) {
        this(feed, rule, ColumnSpec.of(feed, rule, true), ColumnSpec.of(feed, rule, false));
    }

    private CellComparer(FeedConfig f, ColumnRule r, ColumnSpec a, ColumnSpec b) {
        this.rule = r;
        this.type = r.type == null ? ColumnRule.Type.TEXT : r.type;
        this.specA = a;
        this.specB = b;
        this.sameReading = a.sameReading(b);
        this.tol = BigDecimal.valueOf(Math.max(0, r.tolerance));
        this.tolPct = r.tolerancePct == null ? null : BigDecimal.valueOf(Math.abs(r.tolerancePct));
        ColumnRule.ToleranceMode m = r.toleranceMode != null ? r.toleranceMode : f.toleranceMode;
        this.all = m == ColumnRule.ToleranceMode.ALL;
        ColumnRule.PctBase pb = r.tolerancePctBase != null ? r.tolerancePctBase : f.tolerancePctBase;
        this.pctMax = pb == ColumnRule.PctBase.MAX;
        ColumnRule.Rounding rm = r.roundingMode != null ? r.roundingMode : f.roundingMode;
        this.rounding = rm == null ? RoundingMode.HALF_UP : switch (rm) {
            case HALF_EVEN -> RoundingMode.HALF_EVEN;
            case DOWN -> RoundingMode.DOWN;
            default -> RoundingMode.HALF_UP;
        };
        this.nullAsZero = r.nullAsZero != null ? r.nullAsZero : f.nullAsZero;
        this.tolDays = (long) Math.floor(Math.max(0, r.tolerance));
        this.tolNanos = (long) Math.floor(Math.max(0, r.tolerance) * 1e9);
        this.trim = r.trim;
        this.ci = r.caseInsensitive;
        this.textMaps = a.hasMaps() || b.hasMaps();
    }

    /** Compares values already in canonical form (consolidated rows): no maps, plain numbers, ISO dates. */
    static CellComparer canonical(FeedConfig f, ColumnRule r) {
        ColumnSpec c = ColumnSpec.canonical(f, r);
        return new CellComparer(f, r, c, c);
    }

    public ColumnRule rule() { return rule; }
    public ColumnRule.Type type() { return type; }
    public boolean isNumeric() { return type == ColumnRule.Type.NUMERIC; }
    public boolean isTyped() { return rule.typedColumn(); }

    public boolean equal(String a, String b) {
        if (sameReading && a != null && a.equals(b)) return true;
        switch (type) {
            case NUMERIC: return numericEqual(a, b);
            case DATE: case DATETIME: case BOOLEAN: return typedEqual(a, b);
            default: return textEqual(a, b);
        }
    }

    private boolean textEqual(String a, String b) {
        if (textMaps) { a = specA.map(a); b = specB.map(b); }
        if (a == null) a = "";
        if (b == null) b = "";
        if (trim) { a = a.trim(); b = b.trim(); }
        return ci ? a.equalsIgnoreCase(b) : a.equals(b);
    }

    private static boolean rawEqual(String a, String b) {
        return (a == null ? "" : a.trim()).equals(b == null ? "" : b.trim());
    }

    private boolean numericEqual(String a, String b) {
        Object pa = specA.parse(a), pb = specB.parse(b);
        if (pa == ColumnSpec.ERROR || pb == ColumnSpec.ERROR) return rawEqual(a, b);
        if (pa == ColumnSpec.NULL && pb == ColumnSpec.NULL) return true;
        if (nullAsZero) {
            if (pa == ColumnSpec.NULL) pa = BigDecimal.ZERO;
            if (pb == ColumnSpec.NULL) pb = BigDecimal.ZERO;
        }
        if (pa == ColumnSpec.NULL || pb == ColumnSpec.NULL) return false;
        return numbersEqual((BigDecimal) pa, (BigDecimal) pb);
    }

    boolean numbersEqual(BigDecimal x, BigDecimal y) {
        x = normalise(x);
        y = normalise(y);
        BigDecimal diff = x.subtract(y).abs();
        if (diff.signum() == 0) return true;
        boolean absSet = tol.signum() > 0;
        boolean withinAbs = diff.compareTo(tol) <= 0;
        if (tolPct == null) return withinAbs;
        BigDecimal base = pctMax ? x.abs().max(y.abs()) : x.abs();
        boolean withinPct = base.signum() != 0
                && diff.multiply(BigDecimal.valueOf(100)).divide(base, 10, RoundingMode.HALF_UP).compareTo(tolPct) <= 0;
        if (all && absSet) return withinAbs && withinPct;
        return withinAbs || withinPct;
    }

    private BigDecimal normalise(BigDecimal v) {
        if (rule.ignoreDecimals) return v.setScale(0, RoundingMode.DOWN);
        if (rule.round != null) return v.setScale(rule.round, rounding);
        return v;
    }

    private boolean typedEqual(String a, String b) {
        Object pa = specA.parse(a), pb = specB.parse(b);
        if (pa == ColumnSpec.ERROR || pb == ColumnSpec.ERROR) return rawEqual(a, b);
        if (pa == ColumnSpec.NULL || pb == ColumnSpec.NULL) return pa == pb;
        if (pa instanceof Long x && pb instanceof Long y) return Math.abs(x - y) <= tolDays;
        if (pa instanceof LocalDateTime x && pb instanceof LocalDateTime y)
            return Math.abs(Duration.between(x, y).toNanos()) <= tolNanos;
        return pa.equals(pb);
    }

    /** Rule text with the feed defaults resolved, e.g. "numeric, round 2 half_even, tol 0.01 or 0.5%". */
    public String describe() {
        StringBuilder sb = new StringBuilder(type.name().toLowerCase());
        switch (type) {
            case NUMERIC -> {
                if (rule.ignoreDecimals) sb.append(", ignore decimals");
                else {
                    if (rule.round != null)
                        sb.append(", round ").append(rule.round).append(rounding == RoundingMode.HALF_UP ? "" : " " + rounding.name().toLowerCase());
                    sb.append(", tol ").append(BigDecimalUtil.plain(rule.tolerance));
                    if (tolPct != null) {
                        sb.append(all && tol.signum() > 0 ? " and " : " or ").append(BigDecimalUtil.plain(tolPct)).append("%");
                        if (pctMax) sb.append(" of max(|A|,|B|)");
                    }
                }
                if (nullAsZero) sb.append(", null = 0");
                sb.append(specA.describeFormat());
            }
            case DATE -> {
                if (tolDays > 0) sb.append(", tol ").append(tolDays).append(" day(s)");
                sb.append(specA.describeFormat());
                if (!specA.sameReading(specB)) sb.append(" / B").append(specB.describeFormat());
            }
            case DATETIME -> {
                if (tolNanos > 0) sb.append(", tol ").append(BigDecimalUtil.plain(rule.tolerance)).append("s");
                sb.append(specA.describeFormat());
                if (!specA.sameReading(specB)) sb.append(" / B").append(specB.describeFormat());
            }
            case TEXT -> {
                if (ci) sb.append(", case-insensitive");
                if (!trim) sb.append(", no trim");
            }
            default -> { }
        }
        int maps = Math.max(specA.mapSize(), specB.mapSize());
        if (maps > 0) sb.append(", value map (").append(maps).append(")");
        return sb.toString();
    }

    /** test run minus baseline, or null when not numeric (lenient default parse). */
    public static BigDecimal delta(String a, String b) {
        BigDecimal x = BigDecimalUtil.parse(a), y = BigDecimalUtil.parse(b);
        return (x == null || y == null) ? null : y.subtract(x);
    }

    /** Lenient default parse ("1,234.50", "(12.5)", "5%"); for display deltas of values the engine already compared. */
    public static BigDecimal parse(String s) { return BigDecimalUtil.parse(s); }
    public static String plain(BigDecimal d) { return BigDecimalUtil.plain(d); }
}
