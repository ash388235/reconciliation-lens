package com.recon.engine;

import java.math.BigDecimal;
import java.math.RoundingMode;

/** Compares two cell values according to a ColumnRule. Thread-safe. */
public final class CellComparer {
    private final ColumnRule rule;
    private final BigDecimal tol;
    private final BigDecimal tolPct;

    public CellComparer(ColumnRule rule) {
        this.rule = rule;
        this.tol = BigDecimal.valueOf(Math.max(0, rule.tolerance));
        this.tolPct = rule.tolerancePct == null ? null : BigDecimal.valueOf(rule.tolerancePct);
    }

    public boolean isNumeric() { return rule.type == ColumnRule.Type.NUMERIC; }

    public boolean equal(String a, String b) {
        if (rule.type == ColumnRule.Type.NUMERIC) return numericEqual(a, b);
        return textEqual(a, b);
    }

    private boolean textEqual(String a, String b) {
        if (a == null) a = "";
        if (b == null) b = "";
        if (rule.trim) { a = a.trim(); b = b.trim(); }
        return rule.caseInsensitive ? a.equalsIgnoreCase(b) : a.equals(b);
    }

    private boolean numericEqual(String a, String b) {
        BigDecimal x = BigDecimalUtil.parse(a), y = BigDecimalUtil.parse(b);
        if (x == null && y == null) return textEqual(a, b);   // both blank / both non-numeric: compare as text
        if (x == null || y == null) return false;
        x = normalise(x);
        y = normalise(y);
        BigDecimal diff = x.subtract(y).abs();
        if (diff.compareTo(tol) <= 0) return true;
        if (tolPct != null) {
            if (x.signum() == 0) return false;
            BigDecimal pct = diff.multiply(BigDecimal.valueOf(100)).divide(x.abs(), 10, RoundingMode.HALF_UP);
            return pct.compareTo(tolPct) <= 0;
        }
        return false;
    }

    private BigDecimal normalise(BigDecimal v) {
        if (rule.ignoreDecimals) return v.setScale(0, RoundingMode.DOWN);
        if (rule.round != null) return v.setScale(rule.round, RoundingMode.HALF_UP);
        return v;
    }

    /** test run minus baseline, or null when not numeric. */
    public static BigDecimal delta(String a, String b) {
        BigDecimal x = BigDecimalUtil.parse(a), y = BigDecimalUtil.parse(b);
        return (x == null || y == null) ? null : y.subtract(x);
    }

    public static BigDecimal parse(String s) { return BigDecimalUtil.parse(s); }
    public static String plain(BigDecimal d) { return BigDecimalUtil.plain(d); }
}
