package com.recon.service;

import com.recon.engine.CellComparer;
import com.recon.engine.DiffResult;
import com.recon.service.ResultIndex.Entry;
import com.recon.service.ResultIndex.Kind;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.*;
import java.util.function.Function;

/** Turns a DiffResult into JSON-friendly summaries and filtered, sorted, paged row views. */
public final class ResultViews {
    private ResultViews() {}

    public static String groupKey(String[] keyValues) {
        return String.join(String.valueOf(DiffResult.SEP), keyValues);
    }

    public static String display(String group) {
        return group == null ? null : group.replace(DiffResult.SEP, '|');
    }

    static String pct(BigDecimal a, BigDecimal b) {
        if (a == null || b == null || a.signum() == 0) return null;
        return b.subtract(a).multiply(BigDecimal.valueOf(100)).divide(a.abs(), 4, RoundingMode.HALF_UP).stripTrailingZeros().toPlainString();
    }

    static String pctOf(BigDecimal part, BigDecimal whole) {
        if (whole == null || whole.signum() == 0) return null;
        return part.multiply(BigDecimal.valueOf(100)).divide(whole, 2, RoundingMode.HALF_UP).stripTrailingZeros().toPlainString();
    }

    /**
     * Share of a cause in the gross change: |part| / sum of |all causes| in %, 0..100 (null when nothing moved).
     * Used for every "share of change" (UI and Excel): with causes that offset each other a share of the net change
     * can be thousands of % and means nothing.
     */
    public static String shareOfGross(BigDecimal part, BigDecimal gross) {
        if (part == null || gross == null || gross.signum() == 0) return null;
        return part.abs().multiply(BigDecimal.valueOf(100)).divide(gross.abs(), 1, RoundingMode.HALF_UP).stripTrailingZeros().toPlainString();
    }

    /** Scope of a view: a whole feed, or the rows of one grouping (link) having one of the given values. */
    public record Scope(int grouping, Set<String> groups, boolean byKey) {
        public static final Scope ALL = new Scope(-1, null, false);
        public boolean all() { return groups == null; }
    }

    /** Rows with issues in a scope that were counted but not kept as detail rows, and their net change per column. */
    public record NotKept(long rows, Map<String, BigDecimal> deltas) {}

    /**
     * Rows with issues not kept by the engine (memory / row cap) in a scope: exact engine counts (whole feed, or the
     * group statistics of a link scope) minus the kept rows with issues; their change per summable column is the exact
     * total change minus the change of the kept rows with issues. Empty when nothing was dropped (or for key scopes).
     */
    public static NotKept notKept(ResultIndex ix, Scope sc, List<Entry> keptIssues) {
        DiffResult r = ix.result();
        if (!r.issuesTruncated() || (!sc.all() && sc.byKey())) return new NotKept(0, Map.of());
        if (sc.all()) {
            // independent of reviews: computed once per loaded result
            synchronized (NOT_KEPT) {
                NotKept c = NOT_KEPT.get(r);
                if (c != null) return c;
            }
            NotKept c = computeNotKept(ix, sc, keptIssues);
            synchronized (NOT_KEPT) { NOT_KEPT.put(r, c); }
            return c;
        }
        return computeNotKept(ix, sc, keptIssues);
    }

    private static final Map<DiffResult, NotKept> NOT_KEPT = new WeakHashMap<>();

    private static NotKept computeNotKept(ResultIndex ix, Scope sc, List<Entry> keptIssues) {
        DiffResult r = ix.result();
        long exact;
        BigDecimal[] tA, tB;
        int n = r.compareColumns.size();
        if (sc.all()) {
            exact = r.matchedWithDiffs + r.onlyInA + r.onlyInB;
            tA = r.totalsA;
            tB = r.totalsB;
        } else {
            exact = 0;
            tA = new BigDecimal[n];
            tB = new BigDecimal[n];
            for (String v : sc.groups()) {
                DiffResult.GroupStats g = sc.grouping() < 0 || sc.grouping() >= r.groups.size() ? null : r.groups.get(sc.grouping()).get(v);
                if (g == null) continue;
                exact += g.withDiffs + g.onlyA + g.onlyB;
                for (int i = 0; i < n; i++) {
                    if (g.totalsA[i] != null) tA[i] = tA[i] == null ? g.totalsA[i] : tA[i].add(g.totalsA[i]);
                    if (g.totalsB[i] != null) tB[i] = tB[i] == null ? g.totalsB[i] : tB[i].add(g.totalsB[i]);
                }
            }
        }
        long kept = keptIssues.stream().filter(e -> !e.duplicate() || e.kind() != Kind.EQUAL).count();
        long rows = Math.max(0, exact - kept);
        if (rows == 0) return new NotKept(0, Map.of());
        Map<String, BigDecimal> d = new LinkedHashMap<>();
        for (int i = 0; i < n; i++) {
            if (!r.hasTotal(i) || i >= tA.length) continue;
            String col = r.compareColumns.get(i);
            BigDecimal t = (tB[i] == null ? BigDecimal.ZERO : tB[i]).subtract(tA[i] == null ? BigDecimal.ZERO : tA[i]);
            for (Entry e : keptIssues) {
                BigDecimal x = ix.delta(e, col);
                if (x != null) t = t.subtract(x);
            }
            if (t.signum() != 0) d.put(col, t);
        }
        return new NotKept(rows, d);
    }

    // ------------------------------------------------------------------ summary
    public static Map<String, Object> summary(ResultIndex ix, Scope sc) {
        DiffResult r = ix.result();
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("feed", r.feedName);
        m.put("baselineFile", r.baselineFile);
        m.put("testrunFile", r.testrunFile);
        m.put("keyColumns", r.keyColumns);
        m.put("allowDuplicateKeys", r.allowDuplicateKeys);
        m.put("columnsOnlyInA", r.columnsOnlyInA);
        m.put("columnsOnlyInB", r.columnsOnlyInB);
        m.put("columnsIgnored", r.columnsIgnored);
        int n = r.compareColumns.size();
        long[] mism;
        BigDecimal[] tA, tB;
        long rowsA, rowsB, matched, withDiffs, onlyA, onlyB, cells;
        if (sc.all()) {
            m.put("status", r.status());
            rowsA = r.rowsA; rowsB = r.rowsB; matched = r.matchedKeys; withDiffs = r.matchedWithDiffs;
            onlyA = r.onlyInA; onlyB = r.onlyInB; cells = r.cellDiffs;
            m.put("duplicateKeysA", r.duplicateKeysA);
            m.put("duplicateKeysB", r.duplicateKeysB);
            m.put("matchedDuplicateKeys", r.matchedDuplicateKeys);
            m.put("dataQuality", r.dataQualitySummary());
            m.put("partitions", r.partitions);
            m.put("threads", r.threads);
            m.put("elapsedMs", r.elapsedMs);
            m.put("truncated", r.diffRowsTruncated || r.onlyATruncated || r.onlyBTruncated);
            m.put("detailRowsKept", (long) r.diffRows.size() + r.onlyARows.size() + r.onlyBRows.size());
            if (r.detailRowBudget > 0) m.put("detailRowBudget", r.detailRowBudget);
            mism = r.mismatchesPerColumn;
            tA = r.totalsA;
            tB = r.totalsB;
        } else {
            List<Entry> rows = rows(ix, sc);
            mism = new long[n];
            tA = new BigDecimal[n];
            tB = new BigDecimal[n];
            cells = 0;
            if (!sc.byKey()) {
                DiffResult.GroupStats g = new DiffResult.GroupStats(n);
                for (String v : sc.groups()) {
                    DiffResult.GroupStats s = r.groups.get(sc.grouping()).get(v);
                    if (s == null) continue;
                    g.rowsA += s.rowsA; g.rowsB += s.rowsB; g.matched += s.matched; g.withDiffs += s.withDiffs;
                    g.onlyA += s.onlyA; g.onlyB += s.onlyB;
                    for (int i = 0; i < n; i++) { tA[i] = add(tA[i], s.totalsA[i]); tB[i] = add(tB[i], s.totalsB[i]); }
                }
                rowsA = g.rowsA; rowsB = g.rowsB; matched = g.matched; withDiffs = g.withDiffs; onlyA = g.onlyA; onlyB = g.onlyB;
            } else {
                rowsA = rowsB = matched = withDiffs = onlyA = onlyB = 0;
                for (Entry e : rows) {
                    if (e.kind() != Kind.ONLY_B) rowsA++;
                    if (e.kind() != Kind.ONLY_A) rowsB++;
                    if (e.d() != null) matched++;
                    if (e.kind() == Kind.DIFF) withDiffs++;
                    if (e.kind() == Kind.ONLY_A) onlyA++;
                    if (e.kind() == Kind.ONLY_B) onlyB++;
                    for (int i = 0; i < n; i++) if (r.hasTotal(i)) {
                        tA[i] = add(tA[i], CellComparer.parse(ix.value(e, r.compareColumns.get(i), true)));
                        tB[i] = add(tB[i], CellComparer.parse(ix.value(e, r.compareColumns.get(i), false)));
                    }
                }
            }
            for (Entry e : rows) if (e.d() != null) { for (int i : e.d().mismatch()) mism[i]++; cells += e.d().mismatch().length; }
            List<String> gl = sc.groups().stream().map(ResultViews::display).toList();
            m.put("groups", gl.size() > 200 ? gl.subList(0, 200) : gl);
            m.put("groupsTotal", gl.size());
            boolean match = rowsA == rowsB && onlyA == 0 && onlyB == 0 && withDiffs == 0;
            m.put("status", match ? "MATCH" : "DIFF");
        }
        m.put("rowsA", rowsA);
        m.put("rowsB", rowsB);
        m.put("rowCountDiff", rowsB - rowsA);
        m.put("matchedKeys", matched);
        m.put("matchedEqual", matched - withDiffs);
        m.put("matchedWithDiffs", withDiffs);
        m.put("onlyInA", onlyA);
        m.put("onlyInB", onlyB);
        m.put("cellDiffs", cells);
        // unique-key mode: keys with several rows whose first rows are equal are issues too ("All issues" lists them)
        long dupEqual = 0;
        if (sc.all()) { for (DiffResult.RowDiff d : r.equalRows) if (d.duplicate()) dupEqual++; }
        else for (Entry e : rows(ix, sc)) if (e.kind() == Kind.EQUAL && e.duplicate()) dupEqual++;
        m.put("duplicateEqualRows", dupEqual);
        m.put("rowsWithIssues", withDiffs + onlyA + onlyB + dupEqual);
        List<Map<String, Object>> cols = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            Map<String, Object> c = new LinkedHashMap<>();
            c.put("column", r.compareColumns.get(i));
            c.put("rule", r.columnRules.get(i));
            c.put("numeric", r.numeric[i]);
            c.put("mismatches", mism[i]);
            c.put("matchPct", matched == 0 ? 100.0 : Math.round(10000.0 * (matched - mism[i]) / matched) / 100.0);
            if (i < r.columnTypes.size()) c.put("type", r.columnTypes.get(i));
            c.put("rollup", r.hasTotal(i) ? "SUM" : "NONE");
            if (i < r.parseErrorsA.length && r.parseErrorsA[i] + r.parseErrorsB[i] > 0) {
                c.put("parseErrorsA", r.parseErrorsA[i]);
                c.put("parseErrorsB", r.parseErrorsB[i]);
            }
            if (r.hasTotal(i)) {
                BigDecimal a = tA[i] == null ? BigDecimal.ZERO : tA[i], b = tB[i] == null ? BigDecimal.ZERO : tB[i];
                c.put("totalA", CellComparer.plain(a));
                c.put("totalB", CellComparer.plain(b));
                c.put("totalDiff", CellComparer.plain(b.subtract(a)));
                c.put("totalDiffPct", pct(a, b));
            }
            cols.add(c);
        }
        m.put("columns", cols);
        return m;
    }

    private static BigDecimal add(BigDecimal a, BigDecimal b) {
        if (b == null) return a;
        return a == null ? b : a.add(b);
    }

    /** All stored rows in scope. */
    public static List<Entry> rows(ResultIndex ix, Scope sc) {
        if (sc.all()) return ix.all();
        if (sc.byKey()) {
            List<Entry> out = new ArrayList<>();
            for (String k : sc.groups()) { Entry e = ix.byKey(k); if (e != null) out.add(e); }
            return out;
        }
        return ix.byGroups(sc.grouping(), sc.groups());
    }

    // ------------------------------------------------------------------ pages
    public record Query(String filter, String column, String search, String sort, int page, int size) {}

    public static Map<String, Object> page(ResultIndex ix, Scope sc, String tab, Query q,
                                           Function<Entry, List<Map<String, Object>>> links) {
        return page(ix, sc, tab, q, links, null);
    }

    /** Column layout fields shared by row responses: keyColumns, columns, headersA, headersB. */
    public static void layout(DiffResult r, Map<String, Object> m) {
        m.put("keyColumns", r.keyColumns);
        List<Map<String, Object>> cols = new ArrayList<>();
        for (int i = 0; i < r.compareColumns.size(); i++)
            cols.add(Map.of("name", r.compareColumns.get(i), "numeric", r.numeric[i], "rule", r.columnRules.get(i)));
        m.put("columns", cols);
        m.put("headersA", r.headersA);
        m.put("headersB", r.headersB);
    }

    /**
     * One row in the shape used by /rows: key, rawKey, status, cells (matched keys) or row (one side, in that side's
     * header order), links (if given) and annotation (if given; null when the row has no review status).
     */
    public static Map<String, Object> rowJson(DiffResult r, Entry e, Function<Entry, List<Map<String, Object>>> links,
                                              Function<Entry, Map<String, Object>> annotation) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("key", e.keyValues());
        row.put("rawKey", e.key());
        row.put("status", e.kind() == Kind.EQUAL ? (e.duplicate() ? "DUPLICATE" : "MATCH") : e.kind() == Kind.DIFF ? "DIFF" : e.kind() == Kind.ONLY_A ? "ONLY_A" : "ONLY_B");
        if (e.duplicate()) row.put("duplicate", true);
        if (e.s() != null) {
            row.put("row", e.s().row());
            row.put("side", e.kind() == Kind.ONLY_A ? "A" : "B");
        }
        if (e.d() != null) {
            Set<Integer> mm = new HashSet<>();
            for (int i : e.d().mismatch()) mm.add(i);
            List<Map<String, Object>> cells = new ArrayList<>();
            for (int i = 0; i < e.d().a().length; i++) {
                Map<String, Object> c = new HashMap<>();
                c.put("a", e.d().a()[i]);
                c.put("b", e.d().b()[i]);
                c.put("m", mm.contains(i));
                if (r.numeric[i]) {
                    BigDecimal x = CellComparer.parse(e.d().a()[i]), y = CellComparer.parse(e.d().b()[i]);
                    if (x != null && y != null && x.compareTo(y) != 0) {
                        c.put("d", CellComparer.plain(y.subtract(x)));
                        c.put("p", pct(x, y));
                    }
                }
                cells.add(c);
            }
            row.put("cells", cells);
        }
        if (links != null) row.put("links", links.apply(e));
        if (annotation != null) row.put("annotation", annotation.apply(e));
        return row;
    }

    public static Map<String, Object> page(ResultIndex ix, Scope sc, String tab, Query q,
                                           Function<Entry, List<Map<String, Object>>> links,
                                           Function<Entry, Map<String, Object>> annotation) {
        return page(ix, sc, tab, q, links, annotation, null);
    }

    /** As above; {@code keep} (optional) is an extra row filter, e.g. by effective review status. */
    public static Map<String, Object> page(ResultIndex ix, Scope sc, String tab, Query q,
                                           Function<Entry, List<Map<String, Object>>> links,
                                           Function<Entry, Map<String, Object>> annotation,
                                           java.util.function.Predicate<Entry> keep) {
        DiffResult r = ix.result();
        List<Entry> src = rows(ix, sc);
        List<Entry> sel = new ArrayList<>();
        String f = q.filter() == null ? "diffs" : q.filter();
        int col = q.column() == null || q.column().isBlank() ? -1 : r.compareColumns.indexOf(q.column());
        String t = q.search() == null || q.search().isBlank() ? null : q.search().toLowerCase(Locale.ROOT);
        for (Entry e : src) {
            boolean ok = switch (tab) {
                case "onlyA" -> e.kind() == Kind.ONLY_A;
                case "onlyB" -> e.kind() == Kind.ONLY_B;
                case "issues" -> e.hasIssue();
                default -> switch (f) {
                    case "all" -> e.d() != null;
                    case "equal" -> e.kind() == Kind.EQUAL;
                    default -> e.kind() == Kind.DIFF;
                };
            };
            if (!ok) continue;
            if (col >= 0 && (e.d() == null || Arrays.stream(e.d().mismatch()).noneMatch(i -> i == col))) continue;
            if (t != null && !matches(e, t)) continue;
            if (keep != null && !keep.test(e)) continue;
            sel.add(e);
        }
        if (q.sort() != null && !q.sort().isBlank()) {
            String sc2 = q.sort();
            boolean num = ix.isNumeric(sc2);
            if (num) sel.sort(Comparator.comparing((Entry e) -> { BigDecimal d = ix.delta(e, sc2); return d == null ? BigDecimal.ZERO : d.abs(); }).reversed());
            else sel.sort(Comparator.comparing((Entry e) -> Objects.toString(ix.value(e, sc2, true), "")));
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("total", sel.size());
        m.put("page", q.page());
        m.put("size", q.size());
        layout(r, m);
        boolean side = tab.equals("onlyA") || tab.equals("onlyB");
        if (side) m.put("headers", tab.equals("onlyA") ? r.headersA : r.headersB);
        List<Map<String, Object>> rows = new ArrayList<>();
        int from = Math.min(sel.size(), Math.max(0, q.page()) * q.size());
        for (Entry e : sel.subList(from, Math.min(sel.size(), from + q.size()))) rows.add(rowJson(r, e, links, annotation));
        m.put("rows", rows);
        m.put("truncated", r.diffRowsTruncated || r.onlyATruncated || r.onlyBTruncated || ("all".equals(f) && r.equalRowsTruncated));
        return m;
    }

    private static boolean matches(Entry e, String t) {
        if (matches(e.keyValues(), t)) return true;
        if (e.d() != null) return matches(e.d().a(), t) || matches(e.d().b(), t);
        return matches(e.s().row(), t);
    }

    private static boolean matches(String[] vals, String t) {
        for (String v : vals) if (v != null && v.toLowerCase(Locale.ROOT).contains(t)) return true;
        return false;
    }

    private static long issues(DiffResult.GroupStats g) { return g.withDiffs + g.onlyA + g.onlyB; }

    /** Groups of one grouping (e.g. trades by portfolio, or by collateral) with counts. */
    /** sort: name (default), issues (most rows with issues first), rows (most rows first). */
    public static Map<String, Object> groupsPage(DiffResult r, int gi, Query q) {
        Comparator<Map.Entry<String, DiffResult.GroupStats>> byName = Map.Entry.comparingByKey();
        Comparator<Map.Entry<String, DiffResult.GroupStats>> order = switch (q.sort() == null ? "name" : q.sort()) {
            case "issues" -> Comparator.comparingLong((Map.Entry<String, DiffResult.GroupStats> e) -> issues(e.getValue())).reversed().thenComparing(byName);
            case "rows" -> Comparator.comparingLong((Map.Entry<String, DiffResult.GroupStats> e) -> Math.max(e.getValue().rowsA, e.getValue().rowsB)).reversed().thenComparing(byName);
            case "name", "" -> byName;
            default -> throw new IllegalArgumentException("sort for groups must be name, issues or rows");
        };
        var all = r.groups.get(gi).entrySet().stream()
                .filter(e -> "all".equals(q.filter()) || issues(e.getValue()) > 0)
                .filter(e -> q.search() == null || q.search().isBlank()
                        || display(e.getKey()).toLowerCase(Locale.ROOT).contains(q.search().toLowerCase(Locale.ROOT)))
                .sorted(order)
                .toList();
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("total", all.size());
        m.put("page", q.page());
        m.put("size", q.size());
        m.put("grouping", r.groupingNames.get(gi));
        m.put("groupColumns", r.groupingColumns.get(gi));
        List<Map<String, Object>> rows = new ArrayList<>();
        int from = Math.min(all.size(), Math.max(0, q.page()) * q.size());
        for (var e : all.subList(from, Math.min(all.size(), from + q.size()))) {
            DiffResult.GroupStats g = e.getValue();
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("group", e.getKey());
            row.put("display", display(e.getKey()));
            row.put("rowsA", g.rowsA);
            row.put("rowsB", g.rowsB);
            row.put("matched", g.matched);
            row.put("withDiffs", g.withDiffs);
            row.put("onlyA", g.onlyA);
            row.put("onlyB", g.onlyB);
            row.put("issues", issues(g));
            rows.add(row);
        }
        m.put("rows", rows);
        return m;
    }
}
