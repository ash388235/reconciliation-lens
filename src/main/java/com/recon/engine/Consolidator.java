package com.recon.engine;

import java.math.BigDecimal;
import java.math.MathContext;
import java.util.*;

/**
 * Folds all rows that share a key into one consolidated row (header order, plus a trailing row count).
 * Text columns become a canonical set "{v1; v2}" (a single distinct value stays a plain value),
 * numeric columns are aggregated (SUM, AVG, MIN, MAX), SET or FIRST.
 */
final class Consolidator {
    private final ColumnRule.Aggregate[] agg;
    private final boolean[] caseInsensitive;
    private final boolean[] isKey;
    private final boolean[] numeric;

    Consolidator(List<String> headers, FeedConfig cfg) {
        int n = headers.size();
        agg = new ColumnRule.Aggregate[n];
        caseInsensitive = new boolean[n];
        isKey = new boolean[n];
        numeric = new boolean[n];
        for (int i = 0; i < n; i++) {
            String h = headers.get(i);
            ColumnRule r = cfg.ruleFor(h);
            isKey[i] = cfg.keyColumns.contains(h);
            agg[i] = r.type == ColumnRule.Type.IGNORE ? ColumnRule.Aggregate.SET : r.effectiveAggregate();
            caseInsensitive[i] = r.caseInsensitive;
            numeric[i] = r.type == ColumnRule.Type.NUMERIC;
        }
    }

    String[] consolidate(List<String[]> rows) {
        int n = agg.length;
        String[] out = new String[n + 1];
        out[n] = String.valueOf(rows.size());
        for (int i = 0; i < n; i++) {
            if (isKey[i] || agg[i] == ColumnRule.Aggregate.FIRST) { out[i] = rows.get(0)[i]; continue; }
            switch (agg[i]) {
                case SUM, AVG, MIN, MAX -> out[i] = numeric(rows, i, agg[i]);
                default -> out[i] = set(rows, i);
            }
        }
        return out;
    }

    private String numeric(List<String[]> rows, int i, ColumnRule.Aggregate a) {
        BigDecimal acc = null;
        int count = 0;
        for (String[] r : rows) {
            BigDecimal v = BigDecimalUtil.parse(r[i]);
            if (v == null) continue;
            count++;
            if (acc == null) acc = v;
            else acc = switch (a) {
                case MIN -> acc.min(v);
                case MAX -> acc.max(v);
                default -> acc.add(v);
            };
        }
        if (acc == null) return set(rows, i);          // nothing numeric: show the values instead
        if (a == ColumnRule.Aggregate.AVG) acc = acc.divide(BigDecimal.valueOf(count), MathContext.DECIMAL64);
        return BigDecimalUtil.plain(acc);
    }

    private String set(List<String[]> rows, int i) {
        TreeMap<String, String> distinct = new TreeMap<>();   // normalised -> first-seen display value
        for (String[] r : rows) {
            String v = r[i] == null ? "" : r[i].trim();
            if (numeric[i]) {
                BigDecimal d = BigDecimalUtil.parse(v);
                if (d != null) v = BigDecimalUtil.plain(d);
            }
            distinct.putIfAbsent(caseInsensitive[i] ? v.toUpperCase(Locale.ROOT) : v, v);
        }
        if (distinct.size() == 1) return distinct.firstEntry().getValue();
        return "{" + String.join("; ", distinct.values()) + "}";
    }
}
