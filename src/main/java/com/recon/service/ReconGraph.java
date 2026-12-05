package com.recon.service;

import com.recon.engine.CellComparer;
import com.recon.engine.DiffResult;
import com.recon.service.ReconSetup.Link;
import com.recon.service.ResultIndex.Entry;
import com.recon.service.ResultIndex.Kind;

import java.math.BigDecimal;
import java.util.*;

/**
 * Navigation and root-cause attribution across linked feeds of one reconciliation.
 *
 * explain(): for a row of a feed (e.g. portfolio P003) or for the whole feed, follow each outgoing link
 * (portfolio -> trades), take the linked rows that changed / appeared / disappeared, and for each of them look further
 * down its own links (trades -> collateral -> securities) for changed reference rows. Rows are bucketed by root cause
 * (deepest changed reference row), and each bucket carries the summed change of the chosen measure (e.g. rwa).
 */
public final class ReconGraph {
    private static final int MAX_DEPTH = 4;
    private static final int MAX_SAMPLES = 25;

    private final ReconJob job;

    public ReconGraph(ReconJob job) { this.job = job; }

    private ResultIndex idx(String feed) { return job.index(feed); }

    private String feedName(String id) {
        ReconSetup.Feed f = job.setup.feed(id);
        return f == null ? id : f.config.name;
    }

    /** Values a row of feed `from` has for link l's fromColumns (baseline and test-run side), non-blank. */
    public Set<String> fromValues(Link l, Entry e) {
        DiffResult fr = job.result(l.from);
        Set<String> vals = new LinkedHashSet<>();
        if (fr.keyColumns.equals(l.fromColumns)) vals.add(e.key());
        else {
            int gi = fr.groupingIndex(ReconSetup.fromGrouping(l));
            if (gi < 0) return vals;
            addNonBlank(vals, e.groupA(gi));
            addNonBlank(vals, e.groupB(gi));
        }
        return vals;
    }

    /** Values a row of feed `to` has for link l's toColumns. */
    public Set<String> toValues(Link l, Entry e) {
        DiffResult tr = job.result(l.to);
        Set<String> vals = new LinkedHashSet<>();
        if (tr.keyColumns.equals(l.toColumns)) { vals.add(e.key()); return vals; }
        int gi = tr.groupingIndex(ReconSetup.toGrouping(l));
        if (gi < 0) return vals;
        addNonBlank(vals, e.groupA(gi));
        addNonBlank(vals, e.groupB(gi));
        return vals;
    }

    private static void addNonBlank(Set<String> s, String v) {
        if (v != null && !v.replace(String.valueOf(DiffResult.SEP), "").isBlank()) s.add(v);
    }

    /** Rows of l.to linked to the given values. */
    public List<Entry> linkedRows(Link l, Set<String> values) {
        if (values.isEmpty()) return List.of();
        DiffResult tr = job.result(l.to);
        ResultIndex ti = idx(l.to);
        if (tr.keyColumns.equals(l.toColumns)) {
            List<Entry> out = new ArrayList<>();
            for (String v : values) { Entry e = ti.byKey(v); if (e != null) out.add(e); }
            return out;
        }
        return ti.byGroups(tr.groupingIndex(ReconSetup.toGrouping(l)), values);
    }

    /** Rows of l.from that point at the given values of l.to (reverse direction). */
    public List<Entry> referencingRows(Link l, Set<String> values) {
        if (values.isEmpty()) return List.of();
        DiffResult fr = job.result(l.from);
        ResultIndex fi = idx(l.from);
        if (fr.keyColumns.equals(l.fromColumns)) {
            List<Entry> out = new ArrayList<>();
            for (String v : values) { Entry e = fi.byKey(v); if (e != null) out.add(e); }
            return out;
        }
        int gi = fr.groupingIndex(ReconSetup.fromGrouping(l));
        return gi < 0 ? List.of() : fi.byGroups(gi, values);
    }

    /** Counts for a set of linked rows. Uses exact group stats when available (equal rows may be capped). */
    public Map<String, Object> stats(Link l, Set<String> values, boolean forward) {
        String feed = forward ? l.to : l.from;
        DiffResult r = job.result(feed);
        List<String> cols = forward ? l.toColumns : l.fromColumns;
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("link", l.id);
        m.put("feed", feed);
        m.put("feedName", feedName(feed));
        m.put("label", l.label);
        m.put("direction", forward ? "down" : "up");
        m.put("groups", new ArrayList<>(values));
        m.put("display", values.stream().map(ResultViews::display).toList());
        long rowsA = 0, rowsB = 0, issues = 0;
        if (!r.keyColumns.equals(cols)) {
            int gi = r.groupingIndex(forward ? ReconSetup.toGrouping(l) : ReconSetup.fromGrouping(l));
            m.put("grouping", gi < 0 ? null : r.groupingNames.get(gi));
            if (gi >= 0) for (String v : values) {
                DiffResult.GroupStats g = r.groups.get(gi).get(v);
                if (g == null) continue;
                rowsA += g.rowsA; rowsB += g.rowsB; issues += g.withDiffs + g.onlyA + g.onlyB;
            }
        } else {
            m.put("grouping", null);
            for (String v : values) {
                Entry e = idx(feed).byKey(v);
                if (e == null) continue;
                if (e.kind() != Kind.ONLY_B) rowsA++;
                if (e.kind() != Kind.ONLY_A) rowsB++;
                if (e.hasIssue()) issues++;
            }
        }
        m.put("rowsA", rowsA);
        m.put("rowsB", rowsB);
        m.put("issues", issues);
        if (job.isOnDemand(feed)) {
            m.put("onDemand", true);
            m.put("diffed", true);
        }
        return m;
    }

    /** Link stats for an on-demand feed not yet diffed for these values: counts unknown until somebody drills in. */
    private Map<String, Object> pendingStats(Link l, Set<String> values, boolean forward) {
        String feed = forward ? l.to : l.from;
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("link", l.id);
        m.put("feed", feed);
        m.put("feedName", feedName(feed));
        m.put("label", l.label);
        m.put("direction", forward ? "down" : "up");
        m.put("groups", new ArrayList<>(values));
        m.put("display", values.stream().map(ResultViews::display).toList());
        m.put("grouping", null);
        m.put("rowsA", null);
        m.put("rowsB", null);
        m.put("issues", null);
        m.put("onDemand", true);
        m.put("diffed", false);
        return m;
    }

    /** Drill-down / drill-up links for one row of a feed. */
    public List<Map<String, Object>> rowLinks(String feed, Entry e) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Link l : job.setup.linksFrom(feed)) {
            Set<String> v = fromValues(l, e);
            if (v.isEmpty()) continue;
            out.add(job.covered(l.to, l.toColumns, v) ? stats(l, v, true) : pendingStats(l, v, true));
        }
        for (Link l : job.setup.linksTo(feed)) {
            Set<String> v = toValues(l, e);
            if (v.isEmpty()) continue;
            out.add(job.covered(l.from, l.fromColumns, v) ? stats(l, v, false) : pendingStats(l, v, false));
        }
        return out;
    }

    // ================================================================== attribution
    /** One step of a cause chain: a row of a feed and what changed on it. */
    record Step(String feed, String key, Kind kind, List<Map<String, Object>> changes) {
        String id() { return feed + "\u0000" + key; }
    }

    public Map<String, Object> explain(String feed, String key, String measure) {
        DiffResult xr = job.result(feed);
        if (xr == null) throw new NoSuchElementException("No feed " + feed);
        ResultIndex xi = idx(feed);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("feed", feed);
        out.put("feedName", feedName(feed));
        Entry row = null;
        if (key != null) {
            row = xi.byKey(key);
            if (row == null && job.ensure(feed, xr.keyColumns, List.of(key))) {
                xi = idx(feed);
                row = xi.byKey(key);
            }
            if (row == null) throw new NoSuchElementException(feedName(feed) + " " + ResultViews.display(key) + " not found among stored rows");
            out.put("key", row.keyValues());
            out.put("status", row.kind().name());
            out.put("changes", xi.changes(row));
            out.put("deltas", numericDeltas(xi, row));
            prefetch(feed, List.of(row), new HashSet<>(Set.of(feed)), 0);
            out.put("rootCauses", rootCauses(feed, row, new HashSet<>(Set.of(feed)), 0).stream().map(this::chainJson).toList());
        }
        List<Map<String, Object>> links = new ArrayList<>();
        for (Link l : job.setup.linksFrom(feed)) links.add(explainLink(l, row, key, measure, xi));
        out.put("links", links);
        if (row != null) out.put("usedBy", usedBy(feed, row));
        Map<String, Object> od = job.onDemandInfo(feed);
        if (od != null) out.putAll(od);
        return out;
    }

    /**
     * Before walking reference chains from {@code rows}, diff the on-demand reference feeds they lead to, one batch
     * per hop (instead of one diff per row): e.g. all collateral ids of the changed trades, then all their securities.
     */
    void prefetch(String feed, Collection<Entry> rows, Set<String> visited, int depth) {
        if (depth >= MAX_DEPTH || rows.isEmpty()) return;
        for (Link l : job.setup.linksFrom(feed)) {
            if (visited.contains(l.to) || !isLookup(l)) continue;
            Set<String> vals = new LinkedHashSet<>();
            for (Entry e : rows) vals.addAll(fromValues(l, e));
            if (vals.isEmpty()) continue;
            job.ensure(l.to, l.toColumns, vals);
            Set<String> next = new HashSet<>(visited);
            next.add(l.to);
            prefetch(l.to, linkedRows(l, vals), next, depth + 1);
        }
    }

    private Map<String, Object> numericDeltas(ResultIndex xi, Entry row) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (String c : xi.result().compareColumns) {
            if (!xi.isNumeric(c)) continue;
            BigDecimal d = xi.delta(row, c);
            if (d != null && d.signum() != 0) m.put(c, CellComparer.plain(d));
        }
        return m;
    }

    private Map<String, Object> explainLink(Link l, Entry xRow, String xKey, String measure, ResultIndex xi) {
        if (job.isOnDemand(l.to)) {
            // pull the linked rows: of this X row, or (whole feed) of every X row with a difference
            Set<String> want = new LinkedHashSet<>();
            if (xRow != null) want.addAll(fromValues(l, xRow));
            else for (Entry e : xi.all()) if (e.hasIssue()) want.addAll(fromValues(l, e));
            job.ensure(l.to, l.toColumns, want);
        }
        ResultIndex yi = idx(l.to);
        DiffResult yr = yi.result();
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("link", l.id);
        m.put("feed", l.to);
        m.put("feedName", feedName(l.to));
        m.put("label", l.label);

        // which rows of Y are in scope, and the group value(s) that define "in this X row"
        Set<String> scope = xRow == null ? null : fromValues(l, xRow);
        int toGi = yr.keyColumns.equals(l.toColumns) ? -1 : yr.groupingIndex(ReconSetup.toGrouping(l));
        List<Entry> rows;
        if (scope == null) {
            rows = new ArrayList<>();
            for (Entry e : yi.all()) if (e.hasIssue()) rows.add(e);
        } else {
            rows = linkedRows(l, scope).stream().filter(Entry::hasIssue).toList();
        }
        prefetch(l.to, rows.stream().filter(e -> e.kind() == Kind.DIFF).toList(), new HashSet<>(Set.of(l.from, l.to)), 0);

        // measures: numeric columns of Y; default = changed numeric X column that Y also has
        List<String> numericY = yr.compareColumns.stream().filter(yi::isNumeric).toList();
        String primary = measure != null && numericY.contains(measure) ? measure : null;
        List<String> preferred = List.of("rwa", "capital_requirement", "ead", "pse", "exposure", "amount", "value", "mtm");
        if (primary == null && xRow != null) {
            List<String> changed = xi.changedColumns(xRow).stream().filter(numericY::contains).toList();
            for (String c : preferred) if (changed.contains(c)) { primary = c; break; }
            if (primary == null && !changed.isEmpty()) primary = changed.get(0);
        }
        if (primary == null)
            for (String c : preferred) if (numericY.contains(c)) { primary = c; break; }
        if (primary == null && !numericY.isEmpty()) primary = numericY.get(0);
        m.put("measure", primary);
        m.put("measures", numericY);

        // totals for the scope
        Map<String, Object> scopeStats = new LinkedHashMap<>();
        BigDecimal[] tA, tB;
        if (scope == null) {
            scopeStats.put("rowsA", yr.rowsA); scopeStats.put("rowsB", yr.rowsB);
            scopeStats.put("withDiffs", yr.matchedWithDiffs); scopeStats.put("onlyA", yr.onlyInA); scopeStats.put("onlyB", yr.onlyInB);
            tA = yr.totalsA; tB = yr.totalsB;
        } else if (toGi >= 0) {
            DiffResult.GroupStats g = new DiffResult.GroupStats(yr.compareColumns.size());
            for (String v : scope) { DiffResult.GroupStats s = yr.groups.get(toGi).get(v); if (s != null) mergeInto(g, s); }
            scopeStats.put("rowsA", g.rowsA); scopeStats.put("rowsB", g.rowsB);
            scopeStats.put("withDiffs", g.withDiffs); scopeStats.put("onlyA", g.onlyA); scopeStats.put("onlyB", g.onlyB);
            tA = g.totalsA; tB = g.totalsB;
        } else {
            tA = null; tB = null;
            scopeStats.put("rows", linkedRows(l, scope).size());
        }
        m.put("scope", scopeStats);
        if (tA != null) {
            Map<String, Object> totals = new LinkedHashMap<>();
            for (int i = 0; i < yr.compareColumns.size(); i++) {
                if (!yr.numeric[i]) continue;
                BigDecimal a = tA[i] == null ? BigDecimal.ZERO : tA[i], b = tB[i] == null ? BigDecimal.ZERO : tB[i];
                totals.put(yr.compareColumns.get(i), Map.of("a", CellComparer.plain(a), "b", CellComparer.plain(b), "delta", CellComparer.plain(b.subtract(a))));
            }
            m.put("totals", totals);
        }

        // bucket every row with an issue by its cause
        Map<String, Bucket> buckets = new LinkedHashMap<>();
        for (Entry e : rows) {
            String cause;
            String label;
            String kind;
            List<List<Step>> chains = List.of();
            if (e.kind() == Kind.ONLY_A) { kind = "REMOVED"; cause = "removed"; label = "Not in test run (removed)"; }
            else if (e.kind() == Kind.ONLY_B) { kind = "ADDED"; cause = "added"; label = "New in test run (added)"; }
            else {
                chains = rootCauses(l.to, e, new HashSet<>(Set.of(l.from, l.to)), 0);
                String moved = toGi >= 0 && scope != null ? movedLabel(e, toGi, scope) : null;
                if (moved != null) { kind = "MOVED"; cause = "moved:" + moved; label = moved; }
                else if (!chains.isEmpty()) {
                    kind = "REFERENCE_CHANGE";
                    // group chains by root cause; list every intermediate row the cause travelled through
                    Map<String, List<List<Step>>> byRoot = new TreeMap<>();
                    for (List<Step> ch : chains) byRoot.computeIfAbsent(ch.get(ch.size() - 1).id(), k -> new ArrayList<>()).add(ch);
                    List<String> labels = new ArrayList<>();
                    for (List<List<Step>> chs : byRoot.values()) labels.add(rootLabel(chs));
                    List<String> own = yi.changedColumns(e);
                    cause = String.join("|", byRoot.keySet()) + "#" + String.join(",", own);
                    label = String.join(" + ", labels) + (own.isEmpty() ? "" : " → " + feedName(l.to) + " changed: " + String.join(", ", own));
                } else {
                    kind = "OWN_CHANGE";
                    List<String> cc = yi.changedColumns(e);
                    cause = "own:" + String.join(",", cc);
                    label = feedName(l.to) + " values changed: " + String.join(", ", cc);
                }
            }
            Bucket b = buckets.computeIfAbsent(cause, k -> new Bucket());
            b.kind = kind;
            b.label = label;
            if (kind.equals("REFERENCE_CHANGE")) b.own = yi.changedColumns(e);
            if (!chains.isEmpty()) {
                if (b.chains == null) b.chains = new ArrayList<>();
                for (List<Step> ch : chains) if (b.chains.size() < MAX_SAMPLES && b.chains.stream().noneMatch(x -> sameChain(x, ch))) b.chains.add(ch);
            }
            b.count++;
            if (b.samples.size() < MAX_SAMPLES) b.samples.add(e.keyValues());
            for (String c : numericY) {
                BigDecimal d = contribution(yi, e, c, toGi, scope);
                if (d != null) b.deltas.merge(c, d, BigDecimal::add);
            }
        }
        final String pm = primary;
        List<Map<String, Object>> drivers = new ArrayList<>();
        buckets.values().stream()
                .sorted(Comparator.comparing((Bucket b) -> pm == null ? BigDecimal.ZERO : b.deltas.getOrDefault(pm, BigDecimal.ZERO).abs()).reversed()
                        .thenComparing(b -> -b.count))
                .forEach(b -> {
                    Map<String, Object> d = new LinkedHashMap<>();
                    d.put("kind", b.kind);
                    d.put("label", b.chains != null && "REFERENCE_CHANGE".equals(b.kind) ? bucketLabel(b, feedName(l.to)) : b.label);
                    d.put("count", b.count);
                    Map<String, String> deltas = new LinkedHashMap<>();
                    b.deltas.forEach((k, v) -> deltas.put(k, CellComparer.plain(v)));
                    d.put("deltas", deltas);
                    d.put("measureDelta", pm == null ? null : CellComparer.plain(b.deltas.getOrDefault(pm, BigDecimal.ZERO)));
                    d.put("samples", b.samples);
                    if (b.chains != null) d.put("chains", b.chains.stream().map(this::chainJson).toList());
                    drivers.add(d);
                });
        m.put("drivers", drivers);
        m.put("rowsWithIssues", rows.size());
        Map<String, Object> od = job.onDemandInfo(l.to);
        if (od != null) m.putAll(od);

        // reconciliation of the measure between levels: X delta vs sum of Y deltas
        if (xRow != null && pm != null && xi.isNumeric(pm)) {
            BigDecimal xd = xi.delta(xRow, pm);
            BigDecimal yd = BigDecimal.ZERO;
            for (Bucket b : buckets.values()) yd = yd.add(b.deltas.getOrDefault(pm, BigDecimal.ZERO));
            Map<String, Object> rec = new LinkedHashMap<>();
            rec.put("column", pm);
            rec.put("parentDelta", CellComparer.plain(xd));
            rec.put("explainedDelta", CellComparer.plain(yd));
            BigDecimal un = (xd == null ? BigDecimal.ZERO : xd).subtract(yd);
            rec.put("unexplained", CellComparer.plain(un));
            rec.put("explainedPct", xd == null || xd.signum() == 0 ? null : ResultViews.pctOf(yd, xd));
            m.put("reconciliation", rec);
        }
        return m;
    }

    private static void mergeInto(DiffResult.GroupStats into, DiffResult.GroupStats g) {
        into.rowsA += g.rowsA; into.rowsB += g.rowsB; into.matched += g.matched; into.withDiffs += g.withDiffs;
        into.onlyA += g.onlyA; into.onlyB += g.onlyB;
        for (int i = 0; i < into.totalsA.length; i++) {
            if (g.totalsA[i] != null) into.totalsA[i] = into.totalsA[i] == null ? g.totalsA[i] : into.totalsA[i].add(g.totalsA[i]);
            if (g.totalsB[i] != null) into.totalsB[i] = into.totalsB[i] == null ? g.totalsB[i] : into.totalsB[i].add(g.totalsB[i]);
        }
    }

    private String movedLabel(Entry e, int gi, Set<String> scope) {
        String a = e.groupA(gi), b = e.groupB(gi);
        if (a == null || b == null || a.equals(b)) return null;
        boolean inA = scope.contains(a), inB = scope.contains(b);
        if (inA && !inB) return "Moved out to " + ResultViews.display(b);
        if (inB && !inA) return "Moved in from " + ResultViews.display(a);
        return null;
    }

    /** Change of measure c attributable to scope: a row that moved in/out counts only its side inside the scope. */
    private BigDecimal contribution(ResultIndex yi, Entry e, String c, int gi, Set<String> scope) {
        BigDecimal x = CellComparer.parse(yi.value(e, c, true)), y = CellComparer.parse(yi.value(e, c, false));
        if (scope != null && gi >= 0 && e.d() != null) {
            if (!scope.contains(e.groupA(gi))) x = null;
            if (!scope.contains(e.groupB(gi))) y = null;
        }
        if (x == null && y == null) return null;
        return (y == null ? BigDecimal.ZERO : y).subtract(x == null ? BigDecimal.ZERO : x);
    }

    /** Changed reference rows reachable from row e of feed f through outgoing links. Each chain ends at a root cause. */
    List<List<Step>> rootCauses(String f, Entry e, Set<String> visited, int depth) {
        List<List<Step>> out = new ArrayList<>();
        if (depth >= MAX_DEPTH) return out;
        for (Link l : job.setup.linksFrom(f)) {
            if (visited.contains(l.to)) continue;
            if (!isLookup(l)) continue;          // root causes come from reference lookups (link points at the target's key)
            Set<String> vals = fromValues(l, e);
            if (vals.isEmpty()) continue;
            job.ensure(l.to, l.toColumns, vals);       // normally already done by prefetch()
            Set<String> next = new HashSet<>(visited);
            next.add(l.to);
            for (Entry z : linkedRows(l, vals)) {
                Step step = new Step(l.to, z.key(), z.kind(), idx(l.to).changes(z));
                List<List<Step>> deeper = rootCauses(l.to, z, next, depth + 1);
                if (!deeper.isEmpty()) {
                    for (List<Step> d : deeper) {
                        List<Step> ch = new ArrayList<>();
                        ch.add(step);
                        ch.addAll(d);
                        out.add(ch);
                    }
                } else if (z.hasIssue()) {
                    out.add(new ArrayList<>(List.of(step)));
                }
            }
        }
        return out;
    }

    /** A link whose target columns are the target feed's key: each row references at most one row (reference data). */
    public boolean isLookup(Link l) {
        DiffResult tr = job.result(l.to);
        return tr != null && tr.keyColumns.equals(l.toColumns);
    }

    private String stepLabel(Step s) {
        String name = feedName(s.feed()) + " " + ResultViews.display(s.key());
        return switch (s.kind()) {
            case ONLY_A -> name + " missing in test run";
            case ONLY_B -> name + " new in test run";
            default -> s.changes().isEmpty() ? name : name + ": " + String.join(", ", s.changes().stream()
                    .map(c -> c.get("column") + " " + c.get("a") + " → " + c.get("b")).toList());
        };
    }

    /** Root cause label for several chains that end at the same root (e.g. one security held by many collateral pieces). */
    private String rootLabel(List<List<Step>> chains) {
        Step root = chains.get(0).get(chains.get(0).size() - 1);
        LinkedHashMap<String, LinkedHashSet<String>> via = new LinkedHashMap<>();
        for (List<Step> ch : chains)
            for (int i = 0; i < ch.size() - 1; i++)
                via.computeIfAbsent(feedName(ch.get(i).feed()), k -> new LinkedHashSet<>()).add(ResultViews.display(ch.get(i).key()));
        String s = stepLabel(root);
        if (!via.isEmpty()) {
            List<String> parts = new ArrayList<>();
            via.forEach((f, keys) -> parts.add(f + " " + (keys.size() <= 4 ? String.join(", ", keys) : keys.size() + " rows")));
            s += " (via " + String.join(" → ", parts) + ")";
        }
        return s;
    }

    private String chainLabel(List<Step> ch) {
        Step root = ch.get(ch.size() - 1);
        String s = stepLabel(root);
        if (ch.size() > 1) {
            List<String> via = new ArrayList<>();
            for (int i = ch.size() - 2; i >= 0; i--) via.add(feedName(ch.get(i).feed()) + " " + ResultViews.display(ch.get(i).key()));
            s += " (via " + String.join(" → ", via) + ")";
        }
        return s;
    }

    private Map<String, Object> chainJson(List<Step> ch) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("label", chainLabel(ch));
        m.put("steps", ch.stream().map(s -> {
            Map<String, Object> j = new LinkedHashMap<>();
            j.put("feed", s.feed());
            j.put("feedName", feedName(s.feed()));
            j.put("key", ResultViews.display(s.key()));
            j.put("rawKey", s.key());
            j.put("status", s.kind().name());
            j.put("changes", s.changes());
            return j;
        }).toList());
        return m;
    }

    private String bucketLabel(Bucket b, String yName) {
        Map<String, List<List<Step>>> byRoot = new TreeMap<>();
        for (List<Step> ch : b.chains) byRoot.computeIfAbsent(ch.get(ch.size() - 1).id(), k -> new ArrayList<>()).add(ch);
        List<String> labels = new ArrayList<>();
        for (List<List<Step>> chs : byRoot.values()) labels.add(rootLabel(chs));
        return String.join(" + ", labels) + (b.own == null || b.own.isEmpty() ? "" : " → " + yName + " changed: " + String.join(", ", b.own));
    }

    private static boolean sameChain(List<Step> a, List<Step> b) {
        if (a.size() != b.size()) return false;
        for (int i = 0; i < a.size(); i++) if (!a.get(i).id().equals(b.get(i).id())) return false;
        return true;
    }

    private static final class Bucket {
        String kind, label;
        int count;
        List<String[]> samples = new ArrayList<>();
        Map<String, BigDecimal> deltas = new LinkedHashMap<>();
        List<List<Step>> chains;
        List<String> own;
    }

    /** Rows of other feeds that reference this row, and whether they changed (flags possibly stale dependants). */
    private List<Map<String, Object>> usedBy(String feed, Entry row) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Link l : job.setup.linksTo(feed)) {
            Set<String> vals = toValues(l, row);
            job.ensure(l.from, l.fromColumns, vals);
            List<Entry> refs = referencingRows(l, vals);
            if (refs.isEmpty() && vals.isEmpty()) continue;
            Map<String, Object> s = stats(l, vals, false);
            long changed = refs.stream().filter(Entry::hasIssue).count();
            s.put("changedReferencing", changed);
            s.put("samples", refs.stream().limit(MAX_SAMPLES).map(e -> Map.of("key", e.keyValues(), "status", e.kind().name())).toList());
            boolean rowChanged = row.kind() == Kind.DIFF;
            long total = ((Number) s.get("rowsA")).longValue() + ((Number) s.get("rowsB")).longValue();
            if (rowChanged && total > 0 && changed == 0)
                s.put("warning", "This " + feedName(feed) + " changed but none of the " + feedName(l.from)
                        + " rows that use it changed. They may not have been recalculated in the test run.");
            out.add(s);
        }
        return out;
    }

    // ================================================================== feed-wide impact of reference changes
    /** Changed rows of a feed ranked by how many rows reference them (directly) and whether those changed. */
    public List<Map<String, Object>> impact(String feed, int limit) {
        ResultIndex fi = idx(feed);
        // on-demand referencing feeds: one filtered diff per link for every changed row, not one per row
        for (Link l : job.setup.linksTo(feed)) {
            if (!job.isOnDemand(l.from)) continue;
            Set<String> vals = new LinkedHashSet<>();
            for (Entry e : fi.all()) if (e.hasIssue()) vals.addAll(toValues(l, e));
            job.ensure(l.from, l.fromColumns, vals);
        }
        List<Map<String, Object>> out = new ArrayList<>();
        for (Entry e : fi.all()) {
            if (!e.hasIssue()) continue;
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("key", e.keyValues());
            m.put("rawKey", e.key());
            m.put("status", e.kind().name());
            m.put("changes", fi.changes(e));
            List<Map<String, Object>> ub = usedBy(feed, e);
            m.put("usedBy", ub);
            long refs = 0, changed = 0;
            for (Map<String, Object> u : ub) {
                refs += ((Number) u.get("rowsA")).longValue();
                changed += ((Number) u.get("changedReferencing")).longValue();
            }
            m.put("referencingRows", refs);
            m.put("referencingChanged", changed);
            out.add(m);
        }
        out.sort(Comparator.comparing((Map<String, Object> m) -> -((Number) m.get("referencingRows")).longValue()));
        return out.size() > limit ? out.subList(0, limit) : out;
    }
}
