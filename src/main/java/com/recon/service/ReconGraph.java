package com.recon.service;

import com.recon.engine.CellComparer;
import com.recon.engine.DiffResult;
import com.recon.review.ReviewEvent;
import com.recon.review.ReviewSnapshot;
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
    /** Row keys returned per driver as a ready-made scope for /rows?keys= (or POST /rows). */
    static final int MAX_SCOPE_KEYS = 1000;

    private final ReconJob job;
    /** Review state (annotations) to show on drivers and rows; null = not requested. */
    private final ReviewSnapshot review;

    public ReconGraph(ReconJob job) { this(job, null); }

    public ReconGraph(ReconJob job, ReviewSnapshot review) {
        this.job = job;
        this.review = review;
    }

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
        return explainRows(feed, key == null ? null : List.of(key), measure);
    }

    /**
     * Root-cause attribution. keys null: whole feed. One key: that row (row-level detail: changes, deltas,
     * rootCauses, usedBy). Several keys (an explicit or grouped scope, e.g. all portfolios of a desk): the union.
     */
    public Map<String, Object> explainRows(String feed, List<String> keys, String measure) {
        DiffResult xr = job.result(feed);
        if (xr == null) throw new NoSuchElementException("No feed " + feed);
        ResultIndex xi = idx(feed);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("feed", feed);
        out.put("feedName", feedName(feed));
        Entry row = null;
        List<Entry> xRows = null;
        if (keys != null && keys.size() == 1) {
            String key = keys.get(0);
            row = xi.byKey(key);
            if (row == null && job.ensure(feed, xr.keyColumns, List.of(key))) {
                xi = idx(feed);
                row = xi.byKey(key);
            }
            if (row == null) throw new NoSuchElementException(feedName(feed) + " " + ResultViews.display(key) + " not found among stored rows");
            xRows = List.of(row);
            out.put("key", row.keyValues());
            out.put("rawKey", row.key());
            out.put("status", row.kind().name());
            out.put("changes", xi.changes(row));
            out.put("deltas", numericDeltas(xi, row));
            if (review != null) {
                ReviewSnapshot.Effective ef = effective(feed, row);
                out.put("annotation", ef == null ? null : ef.json());
            }
            prefetch(feed, List.of(row), new HashSet<>(Set.of(feed)), 0);
            if (row.kind() == Kind.DIFF) {
                RowCause rc = classify(feed, row, new HashSet<>(Set.of(feed)));
                out.put("rootCauses", rc.chains().stream().map(this::chainJson).toList());
                Map<String, Object> cj = new LinkedHashMap<>();
                cj.put("kind", rc.kind());
                cj.put("driverId", rc.id());
                cj.put("ownInputColumns", rc.kind().equals("REFERENCE_CHANGE") ? List.of() : rc.kind().equals("OWN_CHANGE") ? ownInputsOnly(feed, rc.own()) : rc.own());
                if (rc.roots() != null) cj.put("rootCauses", rc.roots().stream().map(this::rootRef).toList());
                if (!rc.chains().isEmpty()) cj.put("rootChanges", rootChanges(rc.chains()));
                cj.put("label", switch (rc.kind()) {
                    case "REFERENCE_CHANGE" -> "Changed because of reference data: " + bucketLabel(rc.chains());
                    case "MIXED" -> mixedLabel(bucketLabel(rc.chains()), feed, rc.own());
                    default -> "Own change (no linked reference change drove it): " + String.join(", ", ownInputsOnly(feed, rc.own()));
                });
                out.put("cause", cj);
                out.put("unaffectedBy", rc.unaffected());
            } else {
                out.put("rootCauses", rootCauses(feed, row, new HashSet<>(Set.of(feed)), 0).stream().map(this::chainJson).toList());
            }
        } else if (keys != null) {
            job.ensure(feed, xr.keyColumns, keys);
            xi = idx(feed);
            xRows = new ArrayList<>();
            for (String k : new LinkedHashSet<>(keys)) { Entry e = xi.byKey(k); if (e != null) xRows.add(e); }
            out.put("keys", xRows.stream().map(Entry::key).toList());
            out.put("scopeRows", xRows.size());
        }
        List<Map<String, Object>> links = new ArrayList<>();
        List<Link> from = job.setup.linksFrom(feed);
        for (Link l : from) links.add(explainLink(l, xRows, measure, xi));
        out.put("links", links);
        // an aggregate row (a portfolio) with no reference cause of its own: explained by its changed linked detail rows
        if (row != null && out.get("cause") instanceof Map<?, ?> c0 && "OWN_CHANGE".equals(c0.get("kind"))) {
            @SuppressWarnings("unchecked") Map<String, Object> cj = (Map<String, Object>) c0;
            for (int i = 0; i < from.size(); i++) {
                Link l = from.get(i);
                if (isLookup(l) || !hasDrivers(links.get(i))) continue;
                linkedCauseJson(cj, feed, row, l, links.get(i));
                break;
            }
        }
        if (row != null) out.put("usedBy", usedBy(feed, row));
        Map<String, Object> od = job.onDemandInfo(feed);
        if (od != null) out.putAll(od);
        return out;
    }

    /**
     * Before walking reference chains from {@code rows}, diff the on-demand reference feeds they lead to, one batch
     * per hop (instead of one diff per row): e.g. all collateral ids of the changed trades, then all their securities.
     */
    public void prefetch(String feed, Collection<Entry> rows, Set<String> visited, int depth) {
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

    /** /explain of one outgoing link for some rows of l.from (null = the whole feed): drivers, scope totals, reconciliation. */
    public Map<String, Object> explainLink(Link l, List<Entry> xRows, String measure) {
        return explainLink(l, xRows, measure, idx(l.from));
    }

    private Map<String, Object> explainLink(Link l, List<Entry> xRows, String measure, ResultIndex xi) {
        if (job.isOnDemand(l.to)) {
            // pull the linked rows: of these X rows, or (whole feed) of every X row with a difference
            Set<String> want = new LinkedHashSet<>();
            if (xRows != null) for (Entry e : xRows) want.addAll(fromValues(l, e));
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
        m.put("keyColumns", yr.keyColumns);

        // which rows of Y are in scope, and the group value(s) that define "in these X rows"
        Set<String> scope = null;
        if (xRows != null) {
            scope = new LinkedHashSet<>();
            for (Entry e : xRows) scope.addAll(fromValues(l, e));
        }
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
        // measures: numeric columns that add up (rollup SUM); ratios such as risk_weight_pct are not summed
        List<String> numericY = new ArrayList<>();
        for (int i = 0; i < yr.compareColumns.size(); i++) if (yr.hasTotal(i)) numericY.add(yr.compareColumns.get(i));
        String primary = measure != null && numericY.contains(measure) ? measure : null;
        List<String> preferred = List.of("rwa", "capital_requirement", "ead", "pse", "exposure", "amount", "value", "mtm");
        if (primary == null && xRows != null) {
            Set<String> changedX = new LinkedHashSet<>();
            for (Entry e : xRows) changedX.addAll(xi.changedColumns(e));
            List<String> changed = changedX.stream().filter(numericY::contains).toList();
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
                if (!yr.hasTotal(i)) continue;
                BigDecimal a = tA[i] == null ? BigDecimal.ZERO : tA[i], b = tB[i] == null ? BigDecimal.ZERO : tB[i];
                totals.put(yr.compareColumns.get(i), Map.of("a", CellComparer.plain(a), "b", CellComparer.plain(b), "delta", CellComparer.plain(b.subtract(a))));
            }
            m.put("totals", totals);
        }

        // bucket every row with an issue by its cause
        Map<String, Bucket> buckets = new LinkedHashMap<>();
        BigDecimal reviewed = BigDecimal.ZERO;
        for (Entry e : rows) {
            String cause;
            String label;
            String kind;
            String from = null, to = null;
            List<String> roots = null;
            List<List<Step>> chains = List.of();
            List<String> ownIn = null;
            if (e.kind() == Kind.ONLY_A) { kind = "REMOVED"; cause = "REMOVED"; label = "Not in test run (removed)"; }
            else if (e.kind() == Kind.ONLY_B) { kind = "ADDED"; cause = "ADDED"; label = "New in test run (added)"; }
            else if (e.kind() == Kind.EQUAL) { kind = "DUPLICATE"; cause = "DUPLICATE"; label = "Duplicate key: values equal, but the key has several rows (only the first was compared)"; }
            else {
                String[] mv = toGi >= 0 ? moved(e, toGi, scope) : null;
                RowCause rc = mv != null ? null : classify(l.to, e, new HashSet<>(Set.of(l.from, l.to)));
                if (mv != null) {
                    kind = "MOVED";
                    from = mv[0]; to = mv[1];
                    cause = movedId(from, to);
                    label = mv[2];
                } else if (!rc.chains().isEmpty()) {
                    chains = rc.chains();
                    kind = rc.kind();
                    // bucket by root cause (deepest changed reference rows); MIXED also by the row's own input columns
                    roots = rc.roots();
                    cause = rc.id();
                    Map<String, List<List<Step>>> byRoot = new TreeMap<>();
                    for (List<Step> ch : chains) byRoot.computeIfAbsent(ch.get(ch.size() - 1).id(), k -> new ArrayList<>()).add(ch);
                    List<String> labels = new ArrayList<>();
                    for (List<List<Step>> chs : byRoot.values()) labels.add(rootLabel(chs));
                    label = String.join(" + ", labels);
                    if (kind.equals("MIXED")) {
                        ownIn = rc.own();
                        label = mixedLabel(label, l.to, ownIn);
                    }
                } else {
                    kind = "OWN_CHANGE";
                    List<String> cc = yi.changedColumns(e);
                    cause = rc.id();
                    label = feedName(l.to) + " values changed: " + String.join(", ", cc);
                }
            }
            Bucket b = buckets.computeIfAbsent(cause, k -> new Bucket());
            b.id = cause;
            b.kind = kind;
            b.from = from;
            b.to = to;
            if (roots != null) b.roots = roots;
            if (b.label == null || !(kind.equals("REFERENCE_CHANGE") || kind.equals("MIXED"))) b.label = label;
            if (ownIn != null) b.ownInputs = ownIn;
            for (String c : yi.changedColumns(e)) b.own.merge(c, 1, Integer::sum);
            if (!chains.isEmpty()) {
                if (b.chains == null) b.chains = new ArrayList<>();
                for (List<Step> ch : chains) if (b.chains.size() < MAX_SAMPLES && b.chains.stream().noneMatch(x -> sameChain(x, ch))) b.chains.add(ch);
            }
            b.count++;
            if (b.samples.size() < MAX_SAMPLES) b.samples.add(e.keyValues());
            if (b.keys.size() < MAX_SCOPE_KEYS) b.keys.add(e.key());
            ReviewSnapshot.Effective ef = review == null ? null : effective(l.to, e);
            if (review != null) b.review.add(ef);
            for (String c : numericY) {
                BigDecimal d = contribution(yi, e, c, toGi, scope);
                if (d != null) {
                    b.deltas.merge(c, d, BigDecimal::add);
                    if (c.equals(primary) && ef != null && ef.explained()) reviewed = reviewed.add(d);
                }
            }
        }
        final String pm = primary;
        // shares are of the gross change (sum of |cause change|): causes can offset each other, and a share of a
        // near-zero net change (thousands of %) says nothing
        BigDecimal gross0 = BigDecimal.ZERO;
        if (pm != null) for (Bucket b : buckets.values()) gross0 = gross0.add(b.deltas.getOrDefault(pm, BigDecimal.ZERO).abs());
        final BigDecimal gross = gross0;
        List<Map<String, Object>> drivers = new ArrayList<>();
        buckets.values().stream()
                .sorted(Comparator.comparing((Bucket b) -> pm == null ? BigDecimal.ZERO : b.deltas.getOrDefault(pm, BigDecimal.ZERO).abs()).reversed()
                        .thenComparing(b -> -b.count))
                .forEach(b -> {
                    Map<String, Object> d = new LinkedHashMap<>();
                    d.put("kind", b.kind);
                    d.put("driverId", b.id);
                    d.put("label", b.chains != null && "REFERENCE_CHANGE".equals(b.kind) ? bucketLabel(b)
                            : b.chains != null && "MIXED".equals(b.kind) ? mixedLabel(bucketLabel(b), l.to, b.ownInputs) : b.label);
                    d.put("count", b.count);
                    Map<String, String> deltas = new LinkedHashMap<>();
                    b.deltas.forEach((k, v) -> deltas.put(k, CellComparer.plain(v)));
                    d.put("deltas", deltas);
                    d.put("measureDelta", pm == null ? null : CellComparer.plain(b.deltas.getOrDefault(pm, BigDecimal.ZERO)));
                    d.put("sharePct", pm == null ? null : ResultViews.shareOfGross(b.deltas.getOrDefault(pm, BigDecimal.ZERO), gross));
                    List<Map<String, Object>> own = new ArrayList<>();
                    b.own.entrySet().stream().sorted(Map.Entry.<String, Integer>comparingByValue().reversed())
                            .forEach(x -> own.add(Map.of("column", x.getKey(), "count", x.getValue())));
                    d.put("ownColumns", own);
                    if (b.from != null) { d.put("from", b.from); d.put("to", b.to); }
                    if (b.roots != null) d.put("rootCauses", b.roots.stream().map(this::rootRef).toList());
                    if (b.chains != null) d.put("rootChanges", rootChanges(b.chains));
                    if (b.ownInputs != null) {
                        d.put("ownInputColumns", b.ownInputs);
                        d.put("splitNote", "These rows changed because of the reference data AND their own inputs ("
                                + String.join(", ", b.ownInputs) + "). The change is not split between the causes: it is shown here in full.");
                    }
                    d.put("samples", b.samples);
                    Map<String, Object> sc = new LinkedHashMap<>();
                    sc.put("feed", l.to);
                    sc.put("keys", b.keys);
                    sc.put("total", b.count);
                    sc.put("truncated", b.count > b.keys.size());
                    d.put("scope", sc);
                    if (b.chains != null) d.put("chains", b.chains.stream().map(this::chainJson).toList());
                    if (review != null) {
                        ReviewEvent da = review.driver(l.to, b.id);
                        ReviewSnapshot.Effective ann = da != null ? new ReviewSnapshot.Effective(da.status, "DRIVER", da) : review.causes(b.roots);
                        d.put("annotation", ann == null ? null : ann.json());
                        d.put("review", b.review.json());
                    }
                    drivers.add(d);
                });
        m.put("drivers", drivers);
        m.put("grossDelta", pm == null ? null : CellComparer.plain(gross));
        m.put("shareBasis", "GROSS");
        m.put("rowsWithIssues", rows.size());
        Map<String, Object> od = job.onDemandInfo(l.to);
        if (od != null) m.putAll(od);

        // reconciliation of the measure between levels: X delta (row, rows in scope, or whole-feed total) vs sum of Y deltas
        if (pm != null && xi.isNumeric(pm)) {
            BigDecimal xd;
            if (xRows == null) {
                int ci = xi.result().compareColumns.indexOf(pm);
                BigDecimal a = xi.result().totalsA[ci], b = xi.result().totalsB[ci];
                xd = (b == null ? BigDecimal.ZERO : b).subtract(a == null ? BigDecimal.ZERO : a);
            } else {
                xd = BigDecimal.ZERO;
                for (Entry e : xRows) { BigDecimal d = xi.delta(e, pm); if (d != null) xd = xd.add(d); }
            }
            BigDecimal yd = BigDecimal.ZERO;
            for (Bucket b : buckets.values()) yd = yd.add(b.deltas.getOrDefault(pm, BigDecimal.ZERO));
            Map<String, Object> rec = new LinkedHashMap<>();
            rec.put("column", pm);
            rec.put("parentDelta", CellComparer.plain(xd));
            rec.put("explainedDelta", CellComparer.plain(yd));
            rec.put("unexplained", CellComparer.plain(xd.subtract(yd)));
            rec.put("explainedPct", xd.signum() == 0 ? null : ResultViews.pctOf(yd, xd));
            if (xRows == null && xi.result().issuesTruncated()) {
                // part of the change sits in rows that were not kept: it cannot be attributed row by row
                ResultViews.NotKept nk = ResultViews.notKept(xi, ResultViews.Scope.ALL, xi.all().stream().filter(Entry::hasIssue).toList());
                rec.put("notKeptRows", nk.rows());
                rec.put("notKeptDelta", CellComparer.plain(nk.deltas().getOrDefault(pm, BigDecimal.ZERO)));
            }
            if (review != null) {
                // one definition everywhere: unexplained = change minus what reviewed rows below (or the row itself) explain
                BigDecimal un = unexplained(l.from, xRows != null ? xRows : xi.all(), pm);
                if (xRows == null) un = un.add(notKeptUnexplained(l.from, xi, pm));
                BigDecimal rv = xd.subtract(un);
                rec.put("reviewedDelta", CellComparer.plain(rv));
                rec.put("unreviewedDelta", CellComparer.plain(un));
                rec.put("reviewedPct", xd.signum() == 0 ? null : ResultViews.pctOf(rv, xd));
                rec.put("childReviewedDelta", CellComparer.plain(reviewed));
            }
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

    /**
     * Rows whose link group differs between baseline and test run (e.g. a trade moved P002 -> P004).
     * With a scope: only moves across the scope boundary count. Returns {from, to, label} or null.
     */
    private String[] moved(Entry e, int gi, Set<String> scope) {
        String a = e.groupA(gi), b = e.groupB(gi);
        if (a == null || b == null || a.equals(b)) return null;
        String fa = ResultViews.display(a), fb = ResultViews.display(b);
        if (scope == null) return new String[]{fa, fb, "Moved " + fa + " → " + fb};
        boolean inA = scope.contains(a), inB = scope.contains(b);
        if (inA && !inB) return new String[]{fa, fb, "Moved out to " + fb};
        if (inB && !inA) return new String[]{fa, fb, "Moved in from " + fa};
        return null;
    }

    static String movedId(String from, String to) { return "MOVED:" + from + ">" + to; }

    private static List<String> rootIds(List<List<Step>> chains) {
        TreeSet<String> ids = new TreeSet<>();
        for (List<Step> ch : chains) {
            Step r = ch.get(ch.size() - 1);
            ids.add(ReviewSnapshot.causeId(r.feed(), r.key()));
        }
        return new ArrayList<>(ids);
    }

    private Map<String, Object> rootRef(String causeId) {
        int i = causeId.indexOf('/');
        String feed = causeId.substring(0, i), key = causeId.substring(i + 1);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", causeId);
        m.put("feed", feed);
        m.put("feedName", feedName(feed));
        m.put("key", key);
        m.put("rawKey", key.replace('|', DiffResult.SEP));
        return m;
    }

    /**
     * Driver of one row as /explain would bucket it at whole-feed level (independent of any scope): ADDED, REMOVED,
     * MOVED:from>to, REF:root+root or OWN:col,col, with its root-cause ids (the row itself unless REF).
     */
    public ReviewSnapshot.DriverInfo driverInfo(String feed, Entry e) {
        String self = ReviewSnapshot.causeId(feed, e.key());
        if (e.kind() == Kind.ONLY_A) return new ReviewSnapshot.DriverInfo("REMOVED", List.of(self));
        if (e.kind() == Kind.ONLY_B) return new ReviewSnapshot.DriverInfo("ADDED", List.of(self));
        if (e.kind() == Kind.EQUAL) return e.duplicate() ? new ReviewSnapshot.DriverInfo("DUPLICATE", List.of(self)) : new ReviewSnapshot.DriverInfo(null, List.of());
        DiffResult r = job.result(feed);
        for (Link l : job.setup.linksTo(feed)) {
            if (r.keyColumns.equals(l.toColumns)) continue;
            int gi = r.groupingIndex(ReconSetup.toGrouping(l));
            String[] mv = gi < 0 ? null : moved(e, gi, null);
            if (mv != null) return new ReviewSnapshot.DriverInfo(movedId(mv[0], mv[1]), List.of(self));
        }
        RowCause rc = classify(feed, e, new HashSet<>(Set.of(feed)));
        if (rc.kind().equals("REFERENCE_CHANGE")) return new ReviewSnapshot.DriverInfo(rc.id(), rc.roots());
        if (rc.kind().equals("OWN_CHANGE")) {
            Link dl = changedDetailLink(feed, e);
            if (dl != null) return new ReviewSnapshot.DriverInfo(linkedId(dl), List.of(self));
        }
        if (rc.kind().equals("MIXED"))       // explained only when both the reference roots and the row's own change are reviewed
            return ReviewSnapshot.DriverInfo.mixed(rc.id(), rc.roots(), self, rc.own(), derivedColumns(feed));
        return new ReviewSnapshot.DriverInfo(rc.id(), List.of(self));
    }

    /** Driver id and a readable root-cause label of one row (as /explain buckets it at whole-feed level). */
    public String[] causeLabel(String feed, Entry e) {
        if (!e.hasIssue()) return new String[]{null, ""};
        if (e.kind() == Kind.ONLY_A) return new String[]{"REMOVED", "Removed in test run"};
        if (e.kind() == Kind.ONLY_B) return new String[]{"ADDED", "Added in test run"};
        if (e.kind() == Kind.EQUAL) return new String[]{"DUPLICATE", "Duplicate key (only the first row compared)"};
        DiffResult r = job.result(feed);
        for (Link l : job.setup.linksTo(feed)) {
            if (r.keyColumns.equals(l.toColumns)) continue;
            int gi = r.groupingIndex(ReconSetup.toGrouping(l));
            String[] mv = gi < 0 ? null : moved(e, gi, null);
            if (mv != null) return new String[]{movedId(mv[0], mv[1]), mv[2]};
        }
        RowCause rc = classify(feed, e, new HashSet<>(Set.of(feed)));
        if (rc.kind().equals("OWN_CHANGE")) {
            Link dl = changedDetailLink(feed, e);
            if (dl != null) {
                Map<String, Object> le = explainLink(dl, List.of(e), null, idx(feed));
                if (hasDrivers(le)) {
                    Map<String, Object> cj = new LinkedHashMap<>();
                    linkedCauseJson(cj, feed, e, dl, le);
                    return new String[]{(String) cj.get("driverId"), (String) cj.get("label")};
                }
            }
        }
        return new String[]{rc.id(), switch (rc.kind()) {
            case "REFERENCE_CHANGE" -> bucketLabel(rc.chains());
            case "MIXED" -> mixedLabel(bucketLabel(rc.chains()), feed, rc.own());
            default -> "Own change: " + String.join(", ", rc.own());
        }};
    }

    // ------------------------------------------------------------------ aggregate rows explained by linked detail rows
    static String linkedId(Link l) { return "LINKED:" + l.to; }

    private static boolean hasDrivers(Map<String, Object> le) {
        return le != null && le.get("drivers") instanceof List<?> d && !d.isEmpty();
    }

    /**
     * First detail (non-lookup) link of a changed row whose linked rows have differences and are already diffed (e.g. a
     * portfolio's trades). Such a row is explained by those rows, not by an "own change". Null if none.
     */
    public Link changedDetailLink(String feed, Entry e) {
        if (e.kind() != Kind.DIFF) return null;
        for (Link l : job.setup.linksFrom(feed)) {
            if (isLookup(l) || job.result(l.to) == null) continue;
            Set<String> vals = fromValues(l, e);
            if (vals.isEmpty() || !job.covered(l.to, l.toColumns, vals)) continue;
            if (linkedRows(l, vals).stream().anyMatch(Entry::hasIssue)) return l;
        }
        return null;
    }

    /** Own input columns: changed columns minus calculated (derived) ones; all changed columns if only derived ones moved. */
    private List<String> ownInputsOnly(String feed, List<String> changed) {
        List<String> out = new ArrayList<>(changed);
        out.removeAll(derivedColumns(feed));
        return out.isEmpty() ? changed : out;
    }

    /**
     * Fills a /explain "cause" for an aggregate row explained by its linked detail rows: kind LINKED_CHANGE, driverId
     * LINKED:&lt;feed&gt;, the top drivers of the linked rows with their share of the row's change, and the row's changed
     * columns that the detail rows do not have (otherChangedColumns, e.g. trade_count; not counted as an own change).
     */
    @SuppressWarnings("unchecked")
    private void linkedCauseJson(Map<String, Object> cj, String feed, Entry e, Link l, Map<String, Object> le) {
        List<Map<String, Object>> drivers = (List<Map<String, Object>>) le.get("drivers");
        Map<String, Object> rec = (Map<String, Object>) le.get("reconciliation");
        String measure = (String) le.get("measure");
        BigDecimal pd = rec == null ? null : CellComparer.parse((String) rec.get("parentDelta"));
        DiffResult child = job.result(l.to);
        List<String> own = new ArrayList<>();
        for (String c : idx(feed).changedColumns(e)) if (!child.compareColumns.contains(c)) own.add(c);
        List<Map<String, Object>> top = new ArrayList<>();
        List<String> parts = new ArrayList<>();
        for (Map<String, Object> d : drivers) {
            if (top.size() >= 5) break;
            Map<String, Object> t = new LinkedHashMap<>();
            String kind = (String) d.get("kind");
            String lbl = "OWN_CHANGE".equals(kind) ? "own change of " + feedName(l.to) + " (" + String.join(", ",
                    ((List<Map<String, Object>>) d.get("ownColumns")).stream().map(x -> (String) x.get("column")).toList()) + ")"
                    : (String) d.get("label");
            BigDecimal md = d.get("measureDelta") == null ? null : CellComparer.parse((String) d.get("measureDelta"));
            String share = md == null ? null : (String) d.get("sharePct");
            t.put("driverId", d.get("driverId"));
            t.put("kind", kind);
            t.put("label", lbl);
            t.put("count", d.get("count"));
            t.put("measureDelta", d.get("measureDelta"));
            t.put("sharePct", share);
            if (d.get("annotation") != null) t.put("annotation", d.get("annotation"));
            top.add(t);
            if (parts.size() < 3) {
                int n = ((Number) d.get("count")).intValue();
                parts.add(lbl + " (" + n + (n == 1 ? " row" : " rows") + (md == null || measure == null ? "" : ", " + measure + " " + signed(md))
                        + (share == null ? "" : ", " + share + "%") + ")");
            }
        }
        String label = "Explained by linked " + feedName(l.to) + ": " + String.join("; ", parts)
                + (drivers.size() > parts.size() ? "; +" + (drivers.size() - parts.size()) + " more cause" + (drivers.size() - parts.size() == 1 ? "" : "s") : "");
        if (rec != null) {
            BigDecimal un = CellComparer.parse((String) rec.get("unexplained"));
            if (un != null && un.abs().compareTo(BigDecimal.valueOf(Math.max(0.01, tolerance(feed, measure)))) > 0)
                label += "; " + measure + " " + signed(un) + " not accounted for by the linked rows";
        }
        // columns of the aggregate row that its detail rows do not have (counts, averages, capital): changed with them,
        // not an own input change
        if (!own.isEmpty()) label += "; also changed on " + feedName(feed) + " (not in " + feedName(l.to) + "): " + String.join(", ", own);
        cj.put("kind", "LINKED_CHANGE");
        cj.put("driverId", linkedId(l));
        cj.put("link", l.id);
        cj.put("linkedFeed", l.to);
        cj.put("linkedFeedName", feedName(l.to));
        cj.put("measure", measure);
        cj.put("parentDelta", rec == null ? null : rec.get("parentDelta"));
        cj.put("linkedDrivers", top);
        cj.put("ownInputColumns", List.of());
        cj.put("otherChangedColumns", own);
        cj.put("label", label);
    }

    private static String signed(BigDecimal d) { return (d.signum() > 0 ? "+" : "") + CellComparer.plain(d); }

    /** Effective review status of a row (null without annotations). */
    public ReviewSnapshot.Effective effective(String feed, Entry e) {
        if (review == null || review.isEmpty() || !e.hasIssue()) return null;
        return rowReview(feed, e).effective();
    }

    /**
     * Review of one row with issues: its effective status and what of its change is still unexplained, per summable
     * column. Order: the row's own review (ROW, DRIVER, CAUSE); else the roll-up of its children (rows of a linked
     * detail feed, e.g. a portfolio's trades): every child with a difference is reviewed as EXPECTED / EXPLAINED, the
     * row's changed columns are all numeric and its shared measures reconcile with the children's changes within
     * tolerance -> "explained via children" (via CHILDREN); else the FEED review. Unexplained amount of a row that is
     * not explained = its change minus the change of its reviewed children (for columns that exist on the children).
     */
    public record RowReview(ReviewSnapshot.Effective effective, Map<String, BigDecimal> unexplained) {}

    private final Map<String, RowReview> reviewCache = new HashMap<>();

    public RowReview rowReview(String feed, Entry e) { return rowReview(feed, e, 0); }

    private RowReview rowReview(String feed, Entry e, int depth) {
        String ck = feed + "\u0000" + e.key();
        RowReview cached = reviewCache.get(ck);
        if (cached != null) return cached;
        ResultIndex ix = idx(feed);
        DiffResult r = ix.result();
        Map<String, BigDecimal> deltas = new LinkedHashMap<>();
        for (int i = 0; i < r.compareColumns.size(); i++) if (r.hasTotal(i)) {
            BigDecimal d = ix.delta(e, r.compareColumns.get(i));
            if (d != null && d.signum() != 0) deltas.put(r.compareColumns.get(i), d);
        }
        RowReview out;
        if (review == null || review.isEmpty() || !e.hasIssue()) out = new RowReview(null, e.hasIssue() ? deltas : Map.of());
        else {
            ReviewSnapshot.Effective own = review.effectiveOwn(feed, e.key(), () -> driverInfo(feed, e));
            if (own != null) out = new RowReview(own, own.explained() ? Map.of() : deltas);
            else {
                Children ch = depth < MAX_DEPTH ? children(feed, e, depth) : null;
                Map<String, BigDecimal> un = new LinkedHashMap<>(deltas);
                if (ch != null) ch.explained.forEach((c, v) -> { if (r.compareColumns.contains(c)) un.merge(c, v.negate(), BigDecimal::add); });
                un.values().removeIf(v -> v.signum() == 0);
                ReviewSnapshot.Effective ef = ch != null && ch.all && ch.reconciles ? new ReviewSnapshot.Effective(ch.status, "CHILDREN", null) : null;
                if (ef == null) ef = review.feedEffective(feed);
                out = new RowReview(ef, ef != null && ef.explained() ? Map.of() : un);
            }
        }
        reviewCache.put(ck, out);
        return out;
    }

    /** Roll-up of the reviewed children of a row (first detail link with changed children). */
    private record Children(boolean all, boolean reconciles, String status, Map<String, BigDecimal> explained) {}

    private Children children(String feed, Entry e, int depth) {
        for (Link l : job.setup.linksFrom(feed)) {
            if (isLookup(l)) continue;
            Set<String> vals = fromValues(l, e);
            if (vals.isEmpty() || !job.covered(l.to, l.toColumns, vals)) continue;
            ResultIndex ci = idx(l.to);
            if (ci == null) continue;
            DiffResult cr = ci.result();
            int gi = cr.keyColumns.equals(l.toColumns) ? -1 : cr.groupingIndex(ReconSetup.toGrouping(l));
            List<Entry> kids = linkedRows(l, vals).stream().filter(Entry::hasIssue).toList();
            if (kids.isEmpty()) continue;
            boolean all = true;
            boolean allExpected = true;
            Map<String, BigDecimal> ex = new LinkedHashMap<>(), sum = new LinkedHashMap<>();
            for (Entry k : kids) {
                RowReview kr = rowReview(l.to, k, depth + 1);
                boolean kx = kr.effective() != null && kr.effective().explained();
                if (!kx) all = false;
                else if (!"EXPECTED".equals(kr.effective().status())) allExpected = false;
                for (int i = 0; i < cr.compareColumns.size(); i++) if (cr.hasTotal(i)) {
                    String c = cr.compareColumns.get(i);
                    BigDecimal d = contribution(ci, k, c, gi, vals);
                    if (d == null) continue;
                    sum.merge(c, d, BigDecimal::add);
                    if (kx) ex.merge(c, d, BigDecimal::add);
                }
            }
            boolean rec = true;
            DiffResult pr = job.result(feed);
            if (e.d() != null) for (int i : e.d().mismatch()) if (!pr.numeric[i]) rec = false;     // e.g. a changed name: not a roll-up
            ResultIndex pi = idx(feed);
            for (int i = 0; rec && i < pr.compareColumns.size(); i++) {
                String c = pr.compareColumns.get(i);
                if (!pr.hasTotal(i) || !sum.containsKey(c) && !cr.compareColumns.contains(c)) continue;
                BigDecimal pd = pi.delta(e, c);
                BigDecimal resid = (pd == null ? BigDecimal.ZERO : pd).subtract(sum.getOrDefault(c, BigDecimal.ZERO)).abs();
                if (resid.compareTo(BigDecimal.valueOf(Math.max(tolerance(feed, c), 0.01 * kids.size()))) > 0) rec = false;
            }
            return new Children(all, rec, allExpected ? "EXPECTED" : "EXPLAINED", ex);
        }
        return null;
    }

    private double tolerance(String feed, String column) {
        ReconSetup.Feed f = job.setup.feed(feed);
        if (f == null || f.config == null) return 0;
        com.recon.engine.ColumnRule cr = f.config.columns.get(column);
        return cr != null ? cr.tolerance : f.config.defaultTolerance;
    }

    /** Unexplained change of a column over rows (sum of {@link #rowReview} unexplained amounts). */
    public BigDecimal unexplained(String feed, Collection<Entry> rows, String column) {
        BigDecimal t = BigDecimal.ZERO;
        for (Entry e : rows) {
            if (!e.hasIssue()) continue;
            BigDecimal v = rowReview(feed, e).unexplained().get(column);
            if (v != null) t = t.add(v);
        }
        return t;
    }

    /**
     * Whole feed: unexplained change of a column in the rows the engine counted but did not keep (memory cap) = exact
     * total change minus the change of the kept rows; zero when nothing was dropped or a whole-feed review explains them.
     */
    public BigDecimal notKeptUnexplained(String feed, ResultIndex xi, String column) {
        if (!xi.result().issuesTruncated()) return BigDecimal.ZERO;
        ReviewEvent fa = review == null ? null : review.feed(feed);
        if (fa != null && ("EXPECTED".equals(fa.status) || "EXPLAINED".equals(fa.status))) return BigDecimal.ZERO;
        ResultViews.NotKept nk = ResultViews.notKept(xi, ResultViews.Scope.ALL, xi.all().stream().filter(Entry::hasIssue).toList());
        return nk.deltas().getOrDefault(column, BigDecimal.ZERO);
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
        return trace(f, e, visited, depth).chains();
    }

    /**
     * Result of following a row's reference links: the cause chains (each ends at a root cause), the ids of the links
     * that drove the row (its dependent columns changed and the referenced row changed), and the changed referenced
     * rows that did NOT drive it (its dependent columns did not change: e.g. a capped collateral value).
     */
    record Trace(List<List<Step>> chains, Set<String> driving, List<Map<String, Object>> unaffected) {}

    Trace trace(String f, Entry e, Set<String> visited, int depth) {
        List<List<Step>> out = new ArrayList<>();
        Set<String> driving = new LinkedHashSet<>();
        List<Map<String, Object>> unaffected = new ArrayList<>();
        if (depth >= MAX_DEPTH) return new Trace(out, driving, unaffected);
        for (Link l : job.setup.linksFrom(f)) {
            if (visited.contains(l.to)) continue;
            if (!isLookup(l)) continue;          // root causes come from reference lookups (link points at the target's key)
            Set<String> vals = fromValues(l, e);
            if (vals.isEmpty()) continue;
            job.ensure(l.to, l.toColumns, vals);       // normally already done by prefetch()
            boolean dependent = dependentChanged(l, e);
            Set<String> next = new HashSet<>(visited);
            next.add(l.to);
            for (Entry z : linkedRows(l, vals)) {
                Step step = new Step(l.to, z.key(), z.kind(), idx(l.to).changes(z));
                if (!dependent) {
                    // the referenced row changed, but none of this row's columns that depend on it did
                    if (depth == 0 && z.hasIssue() && unaffected.size() < MAX_SAMPLES) {
                        Map<String, Object> u = new LinkedHashMap<>();
                        u.put("link", l.id);
                        u.put("feed", l.to);
                        u.put("feedName", feedName(l.to));
                        u.put("key", ResultViews.display(z.key()));
                        u.put("rawKey", z.key());
                        u.put("status", z.kind().name());
                        u.put("changes", step.changes());
                        Set<String> dep = dependentColumns(l);
                        u.put("dependentColumns", dep == null ? List.of() : new ArrayList<>(dep));
                        unaffected.add(u);
                    }
                    continue;
                }
                Trace deeper = trace(l.to, z, next, depth + 1);
                if (!deeper.chains().isEmpty()) {
                    for (List<Step> d : deeper.chains()) {
                        List<Step> ch = new ArrayList<>();
                        ch.add(step);
                        ch.addAll(d);
                        out.add(ch);
                    }
                    driving.add(l.id);
                    // the referenced row also changed its own inputs (e.g. a haircut AND its security's price): it is a root too
                    if (z.kind() == Kind.DIFF && !ownInputs(l.to, z, deeper.driving()).isEmpty()) out.add(new ArrayList<>(List.of(step)));
                } else if (z.hasIssue()) {
                    out.add(new ArrayList<>(List.of(step)));
                    driving.add(l.id);
                }
            }
        }
        return new Trace(out, driving, unaffected);
    }

    // ------------------------------------------------------------------ dependent and derived columns
    /**
     * Columns of l.from that depend on the referenced l.to row. Declared on the link (dependentColumns), else inferred
     * from the data: changed columns of l.from of which at least 80% of the changes are in rows whose referenced row
     * changed (e.g. trades.collateral_value; not rwa, which also changes with the risk weight). Falls back to the
     * columns that exist under the same name on both feeds. Null = unknown (then any change counts, as before).
     */
    public Set<String> dependentColumns(Link l) {
        if (l.dependentColumns != null && !l.dependentColumns.isEmpty()) return new LinkedHashSet<>(l.dependentColumns);
        DiffResult fr = job.result(l.from), tr = job.result(l.to);
        if (fr == null || tr == null) return null;
        String ck = "dep:" + l.id + ":" + System.identityHashCode(fr) + ":" + System.identityHashCode(tr);
        Object c = job.attributionCache.get(ck);
        if (c == null) {
            Set<String> v = inferDependent(l, fr, tr);
            c = v == null ? NONE : v;
            job.attributionCache.put(ck, c);
        }
        @SuppressWarnings("unchecked") Set<String> out = c == NONE ? null : (Set<String>) c;
        return out;
    }

    private static final Object NONE = new Object();
    private static final int INFER_ROWS = 200_000;

    private Set<String> inferDependent(Link l, DiffResult fr, DiffResult tr) {
        ResultIndex fi = idx(l.from);
        Map<String, int[]> cnt = new LinkedHashMap<>();
        boolean anyRef = false;
        int n = 0;
        for (DiffResult.RowDiff d : fr.diffRows) {
            if (++n > INFER_ROWS) break;
            Entry e = new Entry(Kind.DIFF, d, null);
            Set<String> v = fromValues(l, e);
            boolean ref = false;
            if (!v.isEmpty()) {
                if (!job.covered(l.to, l.toColumns, v)) continue;      // on-demand reference not diffed for it: unknown
                ref = linkedRows(l, v).stream().anyMatch(Entry::hasIssue);
            }
            anyRef |= ref;
            for (String c : fi.changedColumns(e)) cnt.computeIfAbsent(c, k -> new int[2])[ref ? 0 : 1]++;
        }
        if (!anyRef) return null;
        Set<String> out = new LinkedHashSet<>();
        cnt.forEach((c, x) -> { if (x[0] > 0 && x[0] >= 0.8 * (x[0] + x[1])) out.add(c); });
        out.removeAll(l.fromColumns);
        out.removeAll(fr.keyColumns);
        if (out.isEmpty()) {
            for (String c : fr.compareColumns)
                if (tr.compareColumns.contains(c) && !l.fromColumns.contains(c) && !tr.keyColumns.contains(c)) out.add(c);
        }
        return out.isEmpty() ? null : out;
    }

    /**
     * Columns of a feed computed from other columns of the same row (outputs such as ead, rwa). Declared on the feed
     * (derivedColumns), else inferred: columns (other than dependent columns) that changed in at least half of the rows
     * driven by a reference change; with fewer than 3 such rows, the summable numeric columns (rollup SUM).
     */
    public Set<String> derivedColumns(String feed) {
        ReconSetup.Feed f = job.setup.feed(feed);
        if (f != null && f.derivedColumns != null) return new LinkedHashSet<>(f.derivedColumns);
        DiffResult r = job.result(feed);
        if (r == null) return Set.of();
        StringBuilder ck = new StringBuilder("der:" + feed + ":" + System.identityHashCode(r));
        for (Link l : job.setup.linksFrom(feed)) ck.append(':').append(System.identityHashCode(job.result(l.to)));
        Object c = job.attributionCache.get(ck.toString());
        if (c == null) {
            c = inferDerived(feed, r);
            job.attributionCache.put(ck.toString(), c);
        }
        @SuppressWarnings("unchecked") Set<String> out = (Set<String>) c;
        return out;
    }

    private Set<String> inferDerived(String feed, DiffResult r) {
        Set<String> allDep = new HashSet<>();
        Set<String> linkCols = new HashSet<>(r.keyColumns);
        List<Link> lookups = new ArrayList<>();
        for (Link l : job.setup.linksFrom(feed)) {
            linkCols.addAll(l.fromColumns);
            if (!isLookup(l)) continue;
            Set<String> dep = dependentColumns(l);
            if (dep == null) continue;
            allDep.addAll(dep);
            lookups.add(l);
        }
        for (Link l : job.setup.linksTo(feed)) if (!r.keyColumns.equals(l.toColumns)) linkCols.addAll(l.toColumns);
        ResultIndex ix = idx(feed);
        Map<String, Integer> cnt = new LinkedHashMap<>();
        int driven = 0, n = 0;
        for (DiffResult.RowDiff d : r.diffRows) {
            if (++n > INFER_ROWS) break;
            Entry e = new Entry(Kind.DIFF, d, null);
            boolean any = false;
            for (Link l : lookups) {
                if (!dependentChanged(l, e)) continue;
                Set<String> v = fromValues(l, e);
                if (v.isEmpty() || !job.covered(l.to, l.toColumns, v)) continue;
                if (linkedRows(l, v).stream().anyMatch(Entry::hasIssue)) { any = true; break; }
            }
            if (!any) continue;
            driven++;
            for (String c : ix.changedColumns(e)) cnt.merge(c, 1, Integer::sum);
        }
        Set<String> out = new LinkedHashSet<>();
        if (driven >= 3) {
            final int dn = driven;
            cnt.forEach((c, x) -> { if (x >= 0.5 * dn && !allDep.contains(c)) out.add(c); });
        } else {
            for (int i = 0; i < r.compareColumns.size(); i++) {
                String c = r.compareColumns.get(i);
                if (r.hasTotal(i) && !allDep.contains(c) && !linkCols.contains(c)) out.add(c);
            }
        }
        out.removeAll(linkCols);
        return out;
    }

    /** True if row e of l.from changed a column that depends on the referenced row (always true when unknown). */
    public boolean dependentChanged(Link l, Entry e) {
        if (e.d() == null) return e.hasIssue();
        Set<String> dep = dependentColumns(l);
        if (dep == null) return true;
        for (int i : e.d().mismatch()) if (dep.contains(job.result(l.from).compareColumns.get(i))) return true;
        return false;
    }

    /**
     * Own input changes of a changed row: changed columns minus the dependent columns of the links that drove it and
     * minus derived columns. Empty = the row changed only because of its references.
     */
    public List<String> ownInputs(String feed, Entry e, Set<String> drivingLinks) {
        List<String> out = new ArrayList<>(idx(feed).changedColumns(e));
        if (out.isEmpty()) return out;
        for (String id : drivingLinks) {
            Link l = job.setup.link(id);
            if (l == null) continue;
            Set<String> dep = dependentColumns(l);
            if (dep == null) return new ArrayList<>();       // unknown dependent columns: attribute it all to the reference
            out.removeAll(dep);
        }
        out.removeAll(derivedColumns(feed));
        return out;
    }

    /** How one changed row is explained: kind REFERENCE_CHANGE, MIXED or OWN_CHANGE, its driver id, chains and own inputs. */
    record RowCause(String kind, String id, List<List<Step>> chains, List<String> roots, List<String> own,
                    List<Map<String, Object>> unaffected) {}

    RowCause classify(String feed, Entry e, Set<String> visited) {
        Trace t = trace(feed, e, visited, 0);
        if (t.chains().isEmpty()) {
            List<String> cc = idx(feed).changedColumns(e);
            return new RowCause("OWN_CHANGE", "OWN:" + String.join(",", cc), List.of(), null, cc, t.unaffected());
        }
        List<String> own = ownInputs(feed, e, t.driving());
        List<String> roots = rootIds(t.chains());
        if (own.isEmpty()) return new RowCause("REFERENCE_CHANGE", "REF:" + String.join("+", roots), t.chains(), roots, own, t.unaffected());
        return new RowCause("MIXED", mixedId(roots, own), t.chains(), roots, own, t.unaffected());
    }

    static String mixedId(List<String> roots, List<String> own) {
        return "MIXED:" + String.join("+", roots) + "|OWN:" + String.join(",", own);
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

    private String bucketLabel(Bucket b) { return bucketLabel(b.chains); }

    private String mixedLabel(String refLabel, String feed, List<String> own) {
        return "Mixed: " + refLabel + " + own change of " + feedName(feed) + " (" + String.join(", ", own == null ? List.of() : own) + ")";
    }

    /**
     * Structured root changes of a set of chains, one per root: {id, feed, feedName, key, rawKey, status, changes[], via[]}
     * (via: the intermediate feeds and keys the change travelled through), so clients can format the numbers.
     */
    private List<Map<String, Object>> rootChanges(List<List<Step>> chains) {
        Map<String, List<List<Step>>> byRoot = new TreeMap<>();
        for (List<Step> ch : chains) byRoot.computeIfAbsent(ch.get(ch.size() - 1).id(), k -> new ArrayList<>()).add(ch);
        List<Map<String, Object>> out = new ArrayList<>();
        for (List<List<Step>> chs : byRoot.values()) {
            Step root = chs.get(0).get(chs.get(0).size() - 1);
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", ReviewSnapshot.causeId(root.feed(), root.key()));
            m.put("feed", root.feed());
            m.put("feedName", feedName(root.feed()));
            m.put("key", ResultViews.display(root.key()));
            m.put("rawKey", root.key());
            m.put("status", root.kind().name());
            m.put("changes", root.changes());
            LinkedHashMap<String, LinkedHashSet<String>> via = new LinkedHashMap<>();
            for (List<Step> ch : chs)
                for (int i = 0; i < ch.size() - 1; i++)
                    via.computeIfAbsent(ch.get(i).feed(), k -> new LinkedHashSet<>()).add(ResultViews.display(ch.get(i).key()));
            List<Map<String, Object>> vl = new ArrayList<>();
            via.forEach((f, keys) -> vl.add(Map.of("feed", f, "feedName", feedName(f), "keys", new ArrayList<>(keys))));
            m.put("via", vl);
            out.add(m);
        }
        return out;
    }

    private String bucketLabel(List<List<Step>> chainsIn) {
        Map<String, List<List<Step>>> byRoot = new TreeMap<>();
        for (List<Step> ch : chainsIn) byRoot.computeIfAbsent(ch.get(ch.size() - 1).id(), k -> new ArrayList<>()).add(ch);
        List<String> labels = new ArrayList<>();
        for (List<List<Step>> chs : byRoot.values()) labels.add(rootLabel(chs));
        return String.join(" + ", labels);
    }

    private static boolean sameChain(List<Step> a, List<Step> b) {
        if (a.size() != b.size()) return false;
        for (int i = 0; i < a.size(); i++) if (!a.get(i).id().equals(b.get(i).id())) return false;
        return true;
    }

    private static final class Bucket {
        String id, kind, label, from, to;
        int count;
        List<String[]> samples = new ArrayList<>();
        List<String> keys = new ArrayList<>();
        Map<String, BigDecimal> deltas = new LinkedHashMap<>();
        List<List<Step>> chains;
        List<String> roots;
        List<String> ownInputs;
        Map<String, Integer> own = new LinkedHashMap<>();
        ReviewSnapshot.Counter review = new ReviewSnapshot.Counter();
    }

    /**
     * Rows of other feeds that reference this row, and whether they changed (flags possibly stale dependants).
     * A referencing row counts as changed by this row only if one of its dependent columns for the link changed
     * (e.g. trades.collateral_value for trades -> collateral), not merely because it changed for another reason.
     */
    private List<Map<String, Object>> usedBy(String feed, Entry row) {
        List<Map<String, Object>> out = new ArrayList<>();
        Boolean ownChange = null;
        String upstream = null;
        for (Link l : job.setup.linksTo(feed)) {
            Set<String> vals = toValues(l, row);
            job.ensure(l.from, l.fromColumns, vals);
            List<Entry> refs = referencingRows(l, vals);
            if (refs.isEmpty() && vals.isEmpty()) continue;
            Map<String, Object> s = stats(l, vals, false);
            boolean lookup = isLookup(l);
            Set<String> dep = lookup ? dependentColumns(l) : null;
            long changed = refs.stream().filter(e -> lookup ? e.kind() == Kind.DIFF && dependentChanged(l, e) : e.hasIssue()).count();
            long changedAny = refs.stream().filter(Entry::hasIssue).count();
            s.put("changedReferencing", changed);
            s.put("changedReferencingAny", changedAny);
            s.put("dependentColumns", dep == null ? List.of() : new ArrayList<>(dep));
            s.put("samples", refs.stream().limit(MAX_SAMPLES).map(e -> Map.of("key", e.keyValues(), "status", e.kind().name(),
                    "dependentChanged", lookup && e.kind() == Kind.DIFF && dependentChanged(l, e))).toList());
            boolean rowChanged = row.kind() == Kind.DIFF;
            long total = ((Number) s.get("rowsA")).longValue() + ((Number) s.get("rowsB")).longValue();
            if (lookup && rowChanged && total > 0 && changed == 0) {
                if (ownChange == null) {
                    Trace t = trace(feed, row, new HashSet<>(Set.of(feed)), 0);
                    ownChange = t.chains().isEmpty() || !ownInputs(feed, row, t.driving()).isEmpty();
                    if (!t.chains().isEmpty()) upstream = bucketLabel(t.chains());
                }
                String depTxt = dep == null || dep.isEmpty() ? "" : " (" + String.join(", ", dep) + ")";
                String users = feedName(l.from) + " rows";
                if (ownChange) {
                    s.put("warningLevel", "STALE");
                    s.put("warning", "This " + feedName(feed) + " changed its own values but none of the " + users
                            + " that use it changed their dependent columns" + depTxt + ". They may not have been recalculated"
                            + " in the test run, or the change had no effect on them (caps / floors): check whether this is expected.");
                } else {
                    s.put("warningLevel", "CHECK");
                    s.put("warning", "This " + feedName(feed) + " changed only because of upstream reference data"
                            + (upstream == null ? "" : " (" + upstream + ")") + ", and none of the " + users
                            + " that use it changed their dependent columns" + depTxt
                            + ". Usually expected when values are capped or floored: check whether this is expected.");
                }
                s.put("warningId", "STALE:" + l.id);
                if (review != null) {
                    ReviewEvent w = review.warning(feed, row.key(), "STALE:" + l.id);
                    if (w != null) s.put("warningReview", new ReviewSnapshot.Effective(w.status, "WARNING", w).json());
                    s.put("warningDismissed", w != null && ("EXPECTED".equals(w.status) || "EXPLAINED".equals(w.status)));
                }
            }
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
