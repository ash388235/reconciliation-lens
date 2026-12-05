package com.recon.service;

import com.recon.engine.CellComparer;
import com.recon.engine.DiffResult;
import com.recon.engine.DiffResult.RowDiff;
import com.recon.engine.DiffResult.SideRow;

import java.math.BigDecimal;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/** Lookup structures over one feed's DiffResult: by key and by group value of any grouping. Built lazily. */
public final class ResultIndex {
    public enum Kind { DIFF, EQUAL, ONLY_A, ONLY_B }

    /** One row of the result, whatever its kind. */
    public record Entry(Kind kind, RowDiff d, SideRow s) {
        public String[] keyValues() { return d != null ? d.keyValues() : s.keyValues(); }
        public String key() { return ResultViews.groupKey(keyValues()); }
        public String groupA(int gi) { return d != null ? d.groupsA()[gi] : kind == Kind.ONLY_A ? s.groups()[gi] : null; }
        public String groupB(int gi) { return d != null ? d.groupsB()[gi] : kind == Kind.ONLY_B ? s.groups()[gi] : null; }
        /** Unique-key mode and the key had more than one row on a side (only the first row was compared). */
        public boolean duplicate() { return d != null ? d.duplicate() : s != null && s.duplicate(); }
        /** A difference, a one-sided row, or a duplicate key (an equal row with a duplicate key is still an issue). */
        public boolean hasIssue() { return kind != Kind.EQUAL || duplicate(); }
    }

    private final DiffResult r;
    private volatile Map<String, Entry> byKey;
    private final Map<Integer, Map<String, List<Entry>>> byGroup = new ConcurrentHashMap<>();
    private final Map<String, Integer> colIdx = new HashMap<>();

    public ResultIndex(DiffResult r) {
        this.r = r;
        for (int i = 0; i < r.compareColumns.size(); i++) colIdx.put(r.compareColumns.get(i), i);
    }

    public DiffResult result() { return r; }

    public List<Entry> all() {
        List<Entry> out = new ArrayList<>(r.diffRows.size() + r.equalRows.size() + r.onlyARows.size() + r.onlyBRows.size());
        for (RowDiff d : r.diffRows) out.add(new Entry(Kind.DIFF, d, null));
        for (SideRow s : r.onlyARows) out.add(new Entry(Kind.ONLY_A, null, s));
        for (SideRow s : r.onlyBRows) out.add(new Entry(Kind.ONLY_B, null, s));
        for (RowDiff d : r.equalRows) out.add(new Entry(Kind.EQUAL, d, null));
        return out;
    }

    public Entry byKey(String key) {
        if (byKey == null) {
            synchronized (this) {
                if (byKey == null) {
                    Map<String, Entry> m = new HashMap<>();
                    for (Entry e : all()) m.putIfAbsent(e.key(), e);
                    byKey = m;
                }
            }
        }
        return byKey.get(key);
    }

    /** Rows whose group value (baseline or test run side) is one of the given values. De-duplicated, issues first. */
    public List<Entry> byGroups(int gi, Collection<String> values) {
        Map<String, List<Entry>> idx = byGroup.computeIfAbsent(gi, g -> {
            Map<String, List<Entry>> m = new HashMap<>();
            for (Entry e : all()) {
                String a = e.groupA(g), b = e.groupB(g);
                if (a != null) m.computeIfAbsent(a, k -> new ArrayList<>()).add(e);
                if (b != null && !b.equals(a)) m.computeIfAbsent(b, k -> new ArrayList<>()).add(e);
            }
            return m;
        });
        if (values.size() == 1) return idx.getOrDefault(values.iterator().next(), List.of());
        LinkedHashMap<String, Entry> out = new LinkedHashMap<>();
        for (String v : values) for (Entry e : idx.getOrDefault(v, List.of())) out.putIfAbsent(e.key(), e);
        List<Entry> l = new ArrayList<>(out.values());
        l.sort(Comparator.comparing(e -> e.kind() == Kind.EQUAL));
        return l;
    }

    /** Value of a column on the baseline (a=true) or test-run side, or null if that side has no such row/column. */
    public String value(Entry e, String column, boolean a) {
        int k = r.keyColumns.indexOf(column);
        if (k >= 0) return e.keyValues()[k];
        if (e.d() != null) {
            Integer i = colIdx.get(column);
            return i == null ? null : (a ? e.d().a()[i] : e.d().b()[i]);
        }
        if (a != (e.kind() == Kind.ONLY_A)) return null;
        List<String> h = a ? r.headersA : r.headersB;
        int i = h.indexOf(column);
        return i < 0 || i >= e.s().row().length ? null : e.s().row()[i];
    }

    /** Test run minus baseline for a numeric column (rows only on one side count fully). Null if not numeric. */
    public BigDecimal delta(Entry e, String column) {
        BigDecimal x = CellComparer.parse(value(e, column, true)), y = CellComparer.parse(value(e, column, false));
        if (x == null && y == null) return null;
        return (y == null ? BigDecimal.ZERO : y).subtract(x == null ? BigDecimal.ZERO : x);
    }

    /** Changed columns of a DIFF row: column, baseline, test run. */
    public List<Map<String, Object>> changes(Entry e) {
        List<Map<String, Object>> out = new ArrayList<>();
        if (e.d() == null) return out;
        for (int i : e.d().mismatch()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("column", r.compareColumns.get(i));
            m.put("a", e.d().a()[i]);
            m.put("b", e.d().b()[i]);
            if (r.numeric[i]) {
                BigDecimal x = CellComparer.parse(e.d().a()[i]), y = CellComparer.parse(e.d().b()[i]);
                if (x != null && y != null) {
                    m.put("delta", CellComparer.plain(y.subtract(x)));
                    m.put("pct", ResultViews.pct(x, y));
                }
            }
            out.add(m);
        }
        return out;
    }

    public List<String> changedColumns(Entry e) {
        List<String> out = new ArrayList<>();
        if (e.d() != null) for (int i : e.d().mismatch()) out.add(r.compareColumns.get(i));
        return out;
    }

    public boolean isNumeric(String column) {
        Integer i = colIdx.get(column);
        return i != null && r.numeric[i];
    }
}
