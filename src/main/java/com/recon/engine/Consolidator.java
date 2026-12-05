package com.recon.engine;

import java.math.BigDecimal;
import java.math.MathContext;
import java.util.*;

/**
 * Folds all rows that share a key into one consolidated row (header order, plus a trailing row count).
 * Values are read with the side's {@link ColumnSpec} (value maps, number format, dates) and written in canonical form:
 * text columns become a canonical set "{v1; v2}" (a single distinct value stays a plain value),
 * numeric columns are aggregated (SUM, AVG, MIN, MAX), SET or FIRST. A numeric column with a value that does not
 * parse is shown as the set of its values (so it can only match an identical set).
 */
final class Consolidator {
    private final ColumnRule.Aggregate[] agg;
    private final boolean[] caseInsensitive;
    private final boolean[] isKey;
    private final boolean[] numeric;
    private final boolean[] nullAsZero;
    private final ColumnSpec[] spec;      // null for ignored columns

    Consolidator(List<String> headers, FeedConfig cfg, boolean sideA) {
        int n = headers.size();
        agg = new ColumnRule.Aggregate[n];
        caseInsensitive = new boolean[n];
        isKey = new boolean[n];
        numeric = new boolean[n];
        nullAsZero = new boolean[n];
        spec = new ColumnSpec[n];
        for (int i = 0; i < n; i++) {
            String h = headers.get(i);
            ColumnRule r = cfg.ruleFor(h);
            isKey[i] = cfg.keyColumns.contains(h);
            agg[i] = r.type == ColumnRule.Type.IGNORE ? ColumnRule.Aggregate.SET : r.effectiveAggregate();
            caseInsensitive[i] = r.caseInsensitive;
            numeric[i] = r.type == ColumnRule.Type.NUMERIC;
            nullAsZero[i] = r.nullAsZero != null ? r.nullAsZero : cfg.nullAsZero;
            if (r.type != ColumnRule.Type.IGNORE && !isKey[i]) spec[i] = ColumnSpec.of(cfg, r, sideA);
        }
    }

    String[] consolidate(List<String[]> rows) {
        int n = agg.length;
        String[] out = new String[n + 1];
        out[n] = String.valueOf(rows.size());
        for (int i = 0; i < n; i++) {
            if (isKey[i]) { out[i] = rows.get(0)[i]; continue; }
            if (agg[i] == ColumnRule.Aggregate.FIRST) { out[i] = value(rows.get(0)[i], i); continue; }
            switch (agg[i]) {
                case SUM, AVG, MIN, MAX -> out[i] = numeric(rows, i, agg[i]);
                default -> out[i] = set(rows, i);
            }
        }
        return out;
    }

    /** Canonical text of one value (raw text when it does not parse). */
    private String value(String raw, int i) {
        if (spec[i] == null) return raw == null ? "" : raw.trim();
        Object v = spec[i].parse(raw);
        if (v == ColumnSpec.ERROR) return raw == null ? "" : raw.trim();
        if (v instanceof String s) return s.trim();
        return ColumnSpec.canonical(v);
    }

    private String numeric(List<String[]> rows, int i, ColumnRule.Aggregate a) {
        BigDecimal acc = null;
        int count = 0;
        for (String[] r : rows) {
            Object p = spec[i] == null ? ColumnSpec.ERROR : spec[i].parse(r[i]);
            if (p == ColumnSpec.ERROR) return set(rows, i);          // unparseable: show the values instead
            if (p == ColumnSpec.NULL) {
                if (!nullAsZero[i]) continue;
                p = BigDecimal.ZERO;
            }
            BigDecimal v = (BigDecimal) p;
            count++;
            if (acc == null) acc = v;
            else acc = switch (a) {
                case MIN -> acc.min(v);
                case MAX -> acc.max(v);
                default -> acc.add(v);
            };
        }
        if (acc == null) return "";                                  // all null
        if (a == ColumnRule.Aggregate.AVG) acc = acc.divide(BigDecimal.valueOf(count), MathContext.DECIMAL64);
        return BigDecimalUtil.plain(acc);
    }

    private String set(List<String[]> rows, int i) {
        TreeMap<String, String> distinct = new TreeMap<>();   // normalised -> first-seen display value
        for (String[] r : rows) {
            String v = value(r[i], i);
            distinct.putIfAbsent(caseInsensitive[i] ? v.toUpperCase(Locale.ROOT) : v, v);
        }
        if (distinct.size() == 1) return distinct.firstEntry().getValue();
        return "{" + String.join("; ", distinct.values()) + "}";
    }
}
