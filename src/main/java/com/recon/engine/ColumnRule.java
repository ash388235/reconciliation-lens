package com.recon.engine;

/** How one column is compared. */
public class ColumnRule {
    public enum Type { TEXT, NUMERIC, IGNORE }

    /** How rows sharing a key are consolidated when the feed allows duplicate keys. */
    public enum Aggregate { AUTO, SUM, AVG, MIN, MAX, SET, FIRST }

    public Type type = Type.TEXT;
    /** Numeric: absolute tolerance. 0 = exact match. */
    public double tolerance = 0;
    /** Numeric: optional relative tolerance in percent of the baseline value (e.g. 0.5 = 0.5%). */
    public Double tolerancePct;
    /** Numeric: compare only the whole-number part (decimals ignored). */
    public boolean ignoreDecimals;
    /** Numeric: round both sides to this many decimals before comparing. */
    public Integer round;
    /** Text: case-insensitive compare. */
    public boolean caseInsensitive;
    /** Text: trim leading/trailing spaces before comparing. */
    public boolean trim = true;
    /** Only used when the feed allows duplicate keys. AUTO = SUM for numeric, SET for text. */
    public Aggregate aggregate = Aggregate.AUTO;

    public ColumnRule() {}

    public Aggregate effectiveAggregate() {
        if (aggregate == null || aggregate == Aggregate.AUTO) return type == Type.NUMERIC ? Aggregate.SUM : Aggregate.SET;
        if (type != Type.NUMERIC && aggregate != Aggregate.SET && aggregate != Aggregate.FIRST) return Aggregate.SET;
        return aggregate;
    }

    public static ColumnRule of(Type t) {
        ColumnRule r = new ColumnRule();
        r.type = t;
        return r;
    }

    public String describe() {
        StringBuilder sb = new StringBuilder(type.name().toLowerCase());
        if (type == Type.NUMERIC) {
            if (ignoreDecimals) sb.append(", ignore decimals");
            else {
                if (round != null) sb.append(", round ").append(round);
                sb.append(", tol ").append(BigDecimalUtil.plain(tolerance));
                if (tolerancePct != null) sb.append(" or ").append(BigDecimalUtil.plain(tolerancePct)).append("%");
            }
        } else if (type == Type.TEXT) {
            if (caseInsensitive) sb.append(", case-insensitive");
            if (!trim) sb.append(", no trim");
        }
        return sb.toString();
    }
}
