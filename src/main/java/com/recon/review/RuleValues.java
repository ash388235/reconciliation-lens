package com.recon.review;

import com.recon.engine.CellComparer;
import com.recon.engine.DiffResult;
import com.recon.service.ReconGraph;
import com.recon.service.ReconJob;
import com.recon.service.ResultIndex;
import com.recon.service.ResultIndex.Entry;
import com.recon.service.ResultIndex.Kind;
import com.recon.service.ResultViews;
import com.recon.template.TemplateRule;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.*;

/**
 * Reviewed values of template rules: captured when a rule is saved from a review, compared with each new run so a
 * rule only explains the difference that was reviewed (see {@link TemplateRule}).
 */
public final class RuleValues {
    private RuleValues() {}

    /** Rows a DRIVER / FEED rule can carry; above this, give a measure band instead. */
    static final int MAX_ROWS = 10_000;

    /** One annotation a rule produces in a new run: target and, if the difference changed, why. */
    public record Outcome(ReviewEvent.Target target, String mismatch) {}

    // ------------------------------------------------------------------ capture
    static Map<String, TemplateRule.RowValues> capture(ReconJob job, ReviewEvent.Target t) {
        ResultIndex ix = job.index(t.feed);
        if (ix == null) throw new NoSuchElementException("No feed " + t.feed);
        Map<String, TemplateRule.RowValues> out = new LinkedHashMap<>();
        switch (t.type) {
            case "SCHEMA" -> {
                String ch = schemaChange(job, t.feed, t.key);
                if (ch == null) throw new NoSuchElementException("Column " + t.key + " of " + t.feed + " is not a schema change");
                TemplateRule.RowValues v = new TemplateRule.RowValues();
                v.status = ch;
                out.put(t.key, v);
            }
            case "ROW", "CAUSE", "WARNING" -> {
                Entry e = ix.byKey(t.key);
                if (e == null) throw new NoSuchElementException("No row " + ResultViews.display(t.key) + " in " + t.feed);
                out.put(e.key(), values(ix, e));
            }
            case "DRIVER" -> {
                ReconGraph g = new ReconGraph(job);
                for (Entry e : ix.all()) {
                    if (!e.hasIssue()) continue;
                    ReviewSnapshot.DriverInfo d = g.driverInfo(t.feed, e);
                    if (d == null || !t.driver.equals(d.driverId())) continue;
                    put(out, ix, e);
                }
            }
            default -> { for (Entry e : ix.all()) if (e.hasIssue()) put(out, ix, e); }       // FEED
        }
        return out;
    }

    private static void put(Map<String, TemplateRule.RowValues> out, ResultIndex ix, Entry e) {
        if (out.size() >= MAX_ROWS)
            throw new IllegalArgumentException("This review covers more than " + MAX_ROWS + " rows: too many to keep as reviewed values. "
                    + "Add the rule on the template page with a per-row band on a measure instead.");
        out.put(e.key(), values(ix, e));
    }

    /** Kind of difference and the values that define it: changed columns [A, B], or summable columns of a one-sided row. */
    static TemplateRule.RowValues values(ResultIndex ix, Entry e) {
        TemplateRule.RowValues v = new TemplateRule.RowValues();
        v.status = status(e);
        DiffResult r = ix.result();
        if (e.kind() == Kind.DIFF) {
            for (String c : ix.changedColumns(e)) v.values.put(c, new String[]{ix.value(e, c, true), ix.value(e, c, false)});
        } else if (e.kind() == Kind.ONLY_A || e.kind() == Kind.ONLY_B) {
            boolean a = e.kind() == Kind.ONLY_A;
            for (int i = 0; i < r.compareColumns.size(); i++) if (r.hasTotal(i)) {
                String c = r.compareColumns.get(i);
                String x = ix.value(e, c, a);
                v.values.put(c, a ? new String[]{x, null} : new String[]{null, x});
            }
        }
        return v;
    }

    private static String status(Entry e) { return e.kind() == Kind.EQUAL ? (e.duplicate() ? "DUPLICATE" : "MATCH") : e.kind().name(); }

    static TemplateRule.Band band(TemplateRule.Band b) {
        if (b == null || (b.abs == null && b.pct == null)) return null;
        if ((b.abs != null && b.abs < 0) || (b.pct != null && b.pct < 0)) throw new IllegalArgumentException("Band values must not be negative");
        return b;
    }

    static String date(String d) {
        if (d == null || d.isBlank()) return null;
        try {
            return LocalDate.parse(d.trim()).toString();
        } catch (DateTimeParseException e) {
            throw new IllegalArgumentException("expires must be a date yyyy-MM-dd, not " + d);
        }
    }

    static boolean expired(TemplateRule r) {
        return r.expires != null && LocalDate.now().isAfter(LocalDate.parse(r.expires));
    }

    // ------------------------------------------------------------------ apply
    /** What a rule does to a new run: one outcome per row it covers that has an issue. */
    static List<Outcome> apply(ReconJob job, TemplateRule r) {
        ReviewEvent.Target t = r.target;
        if ("SCHEMA".equals(t.type)) {
            // the same column missing (or new) again: the reviewed schema change; anything else is not this rule's
            String now = schemaChange(job, t.feed, t.key);
            if (now == null) return List.of();
            TemplateRule.RowValues was = r.rows == null ? null : r.rows.get(t.key);
            String why = was == null ? "the rule has no reviewed schema change; review the column again and save the rule again"
                    : now.equals(was.status) ? null : "it was " + schemaTxt(was.status) + " when reviewed and is " + schemaTxt(now) + " now";
            return List.of(new Outcome(new ReviewEvent.Target("SCHEMA", t.feed, t.key, null), why));
        }
        ResultIndex ix = job.index(t.feed);
        List<Outcome> out = new ArrayList<>();
        boolean keyed = List.of("ROW", "CAUSE", "WARNING").contains(t.type);
        if (r.rows != null) {
            for (var x : r.rows.entrySet()) {
                Entry e = entry(job, t.feed, x.getKey());
                if (e == null || !e.hasIssue()) continue;
                ReviewEvent.Target at = keyed ? new ReviewEvent.Target(t.type, t.feed, x.getKey(), t.driver)
                        : new ReviewEvent.Target("ROW", t.feed, x.getKey(), null);
                out.add(new Outcome(at, mismatch(ix, e, x.getValue(), r.band)));
            }
        } else if (r.measure != null) {
            List<Entry> rows = new ArrayList<>();
            if (keyed) { Entry e = entry(job, t.feed, t.key); if (e != null) rows.add(e); }
            else {
                ReconGraph g = t.type.equals("DRIVER") ? new ReconGraph(job) : null;
                for (Entry e : ix.all()) {
                    if (!e.hasIssue()) continue;
                    if (g != null) {
                        ReviewSnapshot.DriverInfo d = g.driverInfo(t.feed, e);
                        if (d == null || !t.driver.equals(d.driverId())) continue;
                    }
                    rows.add(e);
                }
            }
            for (Entry e : rows) {
                if (!e.hasIssue()) continue;
                ReviewEvent.Target at = keyed ? new ReviewEvent.Target(t.type, t.feed, e.key(), t.driver) : new ReviewEvent.Target("ROW", t.feed, e.key(), null);
                BigDecimal d = ix.delta(e, r.measure);
                String why = null;
                if (d == null) why = r.measure + " has no numeric change on this row";
                else if ((r.minDelta != null && d.compareTo(BigDecimal.valueOf(r.minDelta)) < 0) || (r.maxDelta != null && d.compareTo(BigDecimal.valueOf(r.maxDelta)) > 0))
                    why = r.measure + " changed by " + CellComparer.plain(d) + ", outside the rule's band [" + (r.minDelta == null ? "-∞" : plain(r.minDelta))
                            + ", " + (r.maxDelta == null ? "+∞" : plain(r.maxDelta)) + "]";
                out.add(new Outcome(at, why));
            }
        } else if (keyed) {
            // saved by an older version without reviewed values: never applied blindly
            Entry e = entry(job, t.feed, t.key);
            if (e != null && e.hasIssue())
                out.add(new Outcome(new ReviewEvent.Target(t.type, t.feed, t.key, t.driver),
                        "the rule has no reviewed values (saved by an older version); review the row again and save the rule again"));
        }
        return out;
    }

    /** MISSING_IN_TEST_RUN, NEW_IN_TEST_RUN, or null when the column is in both files (or not at all). */
    static String schemaChange(ReconJob job, String feed, String column) {
        DiffResult r = job.result(feed);
        if (r == null) return null;
        return r.columnsOnlyInA.contains(column) ? "MISSING_IN_TEST_RUN" : r.columnsOnlyInB.contains(column) ? "NEW_IN_TEST_RUN" : null;
    }

    private static String schemaTxt(String s) {
        return "MISSING_IN_TEST_RUN".equals(s) ? "missing from the test run" : "NEW_IN_TEST_RUN".equals(s) ? "new in the test run" : String.valueOf(s);
    }

    private static String plain(double d) { return CellComparer.plain(BigDecimal.valueOf(d)); }

    private static Entry entry(ReconJob job, String feed, String key) {
        ResultIndex ix = job.index(feed);
        Entry e = ix.byKey(key);
        if (e == null && job.ensure(feed, ix.result().keyColumns, List.of(key))) e = job.index(feed).byKey(key);
        return e;
    }

    /** Null when the row has the reviewed difference (or one within the band); else a description of what changed. */
    static String mismatch(ResultIndex ix, Entry e, TemplateRule.RowValues rv, TemplateRule.Band band) {
        String st = status(e);
        if (!st.equals(rv.status)) return "it was " + kind(rv.status) + " when reviewed and is " + kind(st) + " now";
        TemplateRule.RowValues now = values(ix, e);
        Set<String> was = rv.values.keySet(), is = now.values.keySet();
        if (e.kind() == Kind.DIFF && !was.equals(is)) {
            Set<String> added = new LinkedHashSet<>(is); added.removeAll(was);
            Set<String> gone = new LinkedHashSet<>(was); gone.removeAll(is);
            return (added.isEmpty() ? "" : "now also " + String.join(", ", added) + " changed")
                    + (!added.isEmpty() && !gone.isEmpty() ? "; " : "") + (gone.isEmpty() ? "" : String.join(", ", gone) + " no longer changed");
        }
        for (var x : rv.values.entrySet()) {
            String[] o = x.getValue(), n = now.values.get(x.getKey());
            if (n == null) continue;
            if (!same(o, n, band)) return x.getKey() + ": reviewed " + pair(o) + ", now " + pair(n);
        }
        return null;
    }

    private static String kind(String s) {
        return switch (s) { case "DIFF" -> "changed"; case "ONLY_A" -> "removed"; case "ONLY_B" -> "added"; case "DUPLICATE" -> "a duplicate key"; default -> "equal"; };
    }

    private static String pair(String[] v) {
        String a = v[0] == null ? "–" : v[0], b = v[1] == null ? "–" : v[1];
        BigDecimal x = CellComparer.parse(v[0]), y = CellComparer.parse(v[1]);
        return a + " → " + b + (x != null && y != null ? " (Δ " + CellComparer.plain(y.subtract(x)) + ")" : "");
    }

    /** Same A and B (numbers by value), or with a band: the change B - A (or the one-sided value) within the band. */
    static boolean same(String[] o, String[] n, TemplateRule.Band band) {
        BigDecimal oa = CellComparer.parse(o[0]), ob = CellComparer.parse(o[1]), na = CellComparer.parse(n[0]), nb = CellComparer.parse(n[1]);
        boolean numeric = (o[0] == null || oa != null) && (o[1] == null || ob != null) && (n[0] == null || na != null) && (n[1] == null || nb != null)
                && (oa != null || ob != null);
        if (!numeric) return Objects.equals(o[0], n[0]) && Objects.equals(o[1], n[1]);
        if (band == null)
            return eq(oa, na) && eq(ob, nb);
        BigDecimal od = (ob == null ? BigDecimal.ZERO : ob).subtract(oa == null ? BigDecimal.ZERO : oa);
        BigDecimal nd = (nb == null ? BigDecimal.ZERO : nb).subtract(na == null ? BigDecimal.ZERO : na);
        double allowed = Math.max(band.abs == null ? 0 : band.abs, band.pct == null ? 0 : band.pct / 100 * od.abs().doubleValue());
        return nd.subtract(od).abs().compareTo(BigDecimal.valueOf(allowed)) <= 0;
    }

    private static boolean eq(BigDecimal a, BigDecimal b) { return a == null ? b == null : b != null && a.compareTo(b) == 0; }
}
