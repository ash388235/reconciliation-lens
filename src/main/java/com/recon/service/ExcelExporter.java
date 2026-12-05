package com.recon.service;

import com.recon.engine.CellComparer;
import com.recon.engine.DiffResult;
import com.recon.review.ReviewEvent;
import com.recon.review.ReviewSnapshot;
import com.recon.service.ResultIndex.Entry;
import com.recon.service.ResultIndex.Kind;
import org.apache.poi.ss.usermodel.*;
import org.apache.poi.xssf.streaming.SXSSFWorkbook;

import java.io.IOException;
import java.io.OutputStream;
import java.math.BigDecimal;
import java.util.*;

/**
 * Streams a reconciliation report for one feed (optionally one drill-down scope) to .xlsx, usable as review evidence:
 * numbers are numeric cells, every row with an issue carries its review status, comment, ticket, author and root
 * cause, and the cover sheet carries provenance, review counts and the sign-off state and history.
 */
public final class ExcelExporter {
    private static final int MAX_ROWS = 1_048_000;

    private ExcelExporter() {}

    public static void write(ReconJob job, String feed, ResultViews.Scope scope, String scopeLabel, OutputStream out) throws IOException {
        write(job, feed, scope, scopeLabel, null, null, out);
    }

    /**
     * @param review     review state of the job (annotations, sign-off); null = no review columns filled
     * @param reviewSums review counts of the feed / scope ({@code summary.review}); may be null
     */
    public static void write(ReconJob job, String feed, ResultViews.Scope scope, String scopeLabel, ReviewSnapshot review,
                             Map<String, Object> reviewSums, OutputStream out) throws IOException {
        ResultIndex ix = job.index(feed);
        DiffResult r = ix.result();
        ReconGraph graph = new ReconGraph(job, review == null ? ReviewSnapshot.EMPTY : review);
        try (SXSSFWorkbook wb = new SXSSFWorkbook(200)) {
            Styles st = new Styles(wb);
            Map<String, Object> s = ResultViews.summary(ix, scope);
            Sheet sh = sheet(wb, "Summary");
            int ri = 0;
            text(sh, ri++, st.head, "Reconciliation", job.setup.name);
            text(sh, ri++, null, "Feed", r.feedName);
            if (scopeLabel != null) text(sh, ri++, null, "Scope", scopeLabel);
            // audit / reproducibility: who ran it, which version, on exactly which inputs
            text(sh, ri++, null, "Reconciliation id", job.id);
            text(sh, ri++, null, "Run by", str(job.runBy));
            text(sh, ri++, null, "Started", str(job.started));
            text(sh, ri++, null, "Finished", str(job.finished));
            text(sh, ri++, null, "App version", str(job.appVersion));
            if (job.setup.template != null) text(sh, ri++, null, "Template", job.setup.template + " v" + job.setup.templateVersion);
            ReconJob.FeedState fs = job.feeds.get(feed);
            if (fs != null) {
                for (var side : List.of(Map.entry("Baseline", Optional.ofNullable(fs.baseline)), Map.entry("Test run", Optional.ofNullable(fs.testrun)))) {
                    if (side.getValue().isEmpty()) continue;
                    ReconJob.SourceInfo si = side.getValue().get();
                    text(sh, ri++, null, side.getKey() + " file", str(si.fileName));
                    text(sh, ri++, null, side.getKey() + " location", str(si.location));
                    mixed(sh, ri++, st, side.getKey() + " bytes", si.bytes);
                    text(sh, ri++, null, side.getKey() + " modified", str(si.modifiedAt));
                    text(sh, ri++, null, side.getKey() + " SHA-256", str(si.sha256));
                }
            }
            text(sh, ri++, null, "Exported at", java.time.Instant.now().toString());
            // sign-off and review state
            ri++;
            text(sh, ri++, st.head, "Sign-off", "");
            ReviewEvent so = review == null ? null : review.signoff();
            text(sh, ri++, null, "Sign-off state", so == null ? "PENDING" : so.decision);
            if (so != null) {
                text(sh, ri++, null, "Signed off by", str(so.author));
                text(sh, ri++, null, "Signed off at", str(so.at));
                text(sh, ri++, null, "Sign-off comment", str(so.comment));
            }
            if (review != null) {
                List<ReviewEvent> hist = review.events().stream().filter(e -> ReviewEvent.SIGNOFF.equals(e.kind)).toList();
                for (int i = hist.size() - 1; i >= 0; i--) {
                    ReviewEvent e = hist.get(i);
                    text(sh, ri++, null, "Sign-off history", e.at + "  " + e.decision + "  by " + e.author + (e.comment == null ? "" : "  – " + e.comment));
                }
            }
            if (reviewSums != null) {
                for (String k : List.of("rowsWithIssues", "unexplained", "explained", "EXPECTED", "EXPLAINED", "DEFECT", "OPEN", "UNREVIEWED",
                        "rowsKept", "rowsNotKept", "notKeptUnexplained"))
                    if (reviewSums.get(k) != null) mixed(sh, ri++, st, "Review: " + k, reviewSums.get(k));
                if (reviewSums.get("rowsNotKept") instanceof Number nk && nk.longValue() > 0)
                    text(sh, ri++, null, "Rows not kept", nk + " row(s) with differences were not kept for row-level review (memory cap); "
                            + "they are counted as unexplained unless the whole dataset is reviewed. Counts and totals are exact.");
                Object ud = reviewSums.get("unexplainedDeltas");
                if (ud instanceof Map<?, ?> m) for (var e : m.entrySet()) mixed(sh, ri++, st, "Unexplained change: " + e.getKey(), e.getValue());
            }
            ri++;
            text(sh, ri++, st.head, "Counts", "");
            for (var e : s.entrySet()) {
                if (e.getKey().equals("columns") || e.getKey().equals("dataQuality")) continue;
                mixed(sh, ri++, st, e.getKey(), e.getValue());
            }
            if (s.get("dataQuality") instanceof Map<?, ?> dq)
                for (var e : dq.entrySet()) {
                    if (e.getValue() instanceof Collection<?> || e.getValue() instanceof Map<?, ?>) continue;
                    mixed(sh, ri++, st, "dataQuality." + e.getKey(), e.getValue());
                }
            List<Map<String, Object>> schema = schemaRows(r, reviewSums);
            if (!schema.isEmpty()) {
                ri++;
                text(sh, ri++, st.head, "Schema changes", "");
                for (Map<String, Object> x : schema)
                    text(sh, ri++, "ERROR".equals(x.get("severity")) ? st.bad : null, "Column " + x.get("column"),
                            changeTxt(x.get("change")) + " · " + x.get("severity") + " · " + reviewTxt(x.get("annotation")));
            }

            sh = sheet(wb, "Columns");
            text(sh, 0, st.head, "column", "type", "rule", "mismatches", "match %", "total baseline", "total test run", "total diff", "total diff %",
                    "unparseable A", "unparseable B");
            ri = 1;
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> cols = (List<Map<String, Object>>) s.get("columns");
            for (Map<String, Object> c : cols) {
                Row x = sh.createRow(ri++);
                int ci = 0;
                str(x, ci++, c.get("column"));
                str(x, ci++, c.get("type"));
                str(x, ci++, c.get("rule"));
                num(x, ci++, c.get("mismatches"), st.integer);
                num(x, ci++, c.get("matchPct"), st.number);
                for (String k : List.of("totalA", "totalB", "totalDiff", "totalDiffPct")) num(x, ci++, c.get(k), st.number);
                num(x, ci++, c.get("parseErrorsA"), st.integer);
                num(x, ci++, c.get("parseErrorsB"), st.integer);
            }

            List<Entry> rows = ResultViews.rows(ix, scope);
            String[] reviewCols = {"status", "review", "review via", "comment", "ticket", "reviewed by", "reviewed at", "rule", "root cause / driver", "driver id"};

            sh = sheet(wb, "Differences");
            List<String> h = new ArrayList<>(r.keyColumns);
            h.addAll(Arrays.asList(reviewCols));
            h.add("diff columns");
            for (String c : r.compareColumns) { h.add(c + " [A]"); h.add(c + " [B]"); }
            text(sh, 0, st.head, h.toArray(new String[0]));
            ri = 1;
            int k = r.keyColumns.size();
            int first = k + reviewCols.length + 1;
            for (Entry e : rows) {
                if (ri >= MAX_ROWS) break;
                if (e.d() == null || !e.hasIssue()) continue;          // changed rows and duplicate keys
                var d = e.d();
                Row x = sh.createRow(ri++);
                int ci = 0;
                for (String v : d.keyValues()) x.createCell(ci++).setCellValue(v);
                ci = reviewCells(x, ci, feed, e, graph);
                StringJoiner names = new StringJoiner(", ");
                Set<Integer> mm = new HashSet<>();
                for (int i : d.mismatch()) { mm.add(i); names.add(r.compareColumns.get(i)); }
                x.createCell(ci).setCellValue(names.toString());
                for (int i = 0; i < d.a().length; i++) {
                    Cell a = value(x, first + 2 * i, d.a()[i], r.numeric[i], mm.contains(i) ? st.badNumber : st.number);
                    Cell b = value(x, first + 1 + 2 * i, d.b()[i], r.numeric[i], mm.contains(i) ? st.badNumber : st.number);
                    if (mm.contains(i)) {
                        if (a.getCellType() == CellType.STRING) a.setCellStyle(st.bad);
                        if (b.getCellType() == CellType.STRING) b.setCellStyle(st.bad);
                    }
                }
            }

            sh = sheet(wb, "Cell Diffs");
            List<String> h2 = new ArrayList<>(r.keyColumns);
            h2.addAll(List.of("column", "baseline", "test run", "difference", "difference %"));
            text(sh, 0, st.head, h2.toArray(new String[0]));
            ri = 1;
            outer:
            for (Entry e : rows) {
                if (e.kind() != Kind.DIFF) continue;
                for (Map<String, Object> c : ix.changes(e)) {
                    if (ri >= MAX_ROWS) break outer;
                    Row x = sh.createRow(ri++);
                    int ci = 0;
                    for (String v : e.keyValues()) x.createCell(ci++).setCellValue(v);
                    String col = str(c.get("column"));
                    x.createCell(ci++).setCellValue(col);
                    boolean numeric = ix.isNumeric(col);
                    value(x, ci++, str(c.get("a")), numeric, st.number);
                    value(x, ci++, str(c.get("b")), numeric, st.number);
                    num(x, ci++, c.get("delta"), st.number);
                    num(x, ci++, c.get("pct"), st.number);
                }
            }

            if (!schema.isEmpty()) {
                sh = sheet(wb, "Schema Changes");
                text(sh, 0, st.head, "column", "change", "severity", "counted as issue", "review", "review via", "comment", "ticket", "reviewed by", "reviewed at");
                ri = 1;
                for (Map<String, Object> x : schema) {
                    Row y = sh.createRow(ri++);
                    @SuppressWarnings("unchecked") Map<String, Object> an = (Map<String, Object>) x.get("annotation");
                    String[] v = {str(x.get("column")), changeTxt(x.get("change")), str(x.get("severity")), Boolean.TRUE.equals(x.get("counted")) ? "yes" : "no (warning)",
                            an == null ? "UNREVIEWED" : str(an.get("status")), an == null ? "" : str(an.get("via")), an == null ? "" : str(an.get("comment")),
                            an == null ? "" : str(an.get("ticket")), an == null ? "" : str(an.get("author")), an == null ? "" : str(an.get("at"))};
                    for (int i = 0; i < v.length; i++) y.createCell(i).setCellValue(v[i]);
                }
            }

            causesSheet(wb, st, job, feed, scope, rows, graph);

            side(wb, st, "Only In Baseline", r, r.headersA, rows, Kind.ONLY_A, feed, graph, reviewCols);
            side(wb, st, "Only In Test Run", r, r.headersB, rows, Kind.ONLY_B, feed, graph, reviewCols);

            if (scope.groups() == null) {
                sh = sheet(wb, "Duplicate Keys");
                text(sh, 0, st.head, "side", "key", "occurrences", "source lines");
                ri = 1;
                for (DiffResult.DuplicateKey d : r.duplicates) {
                    Row x = sh.createRow(ri++);
                    x.createCell(0).setCellValue(DiffResult.side(d.side()));
                    x.createCell(1).setCellValue(d.key());
                    x.createCell(2).setCellValue(d.count());
                    StringJoiner sj = new StringJoiner(", ");
                    for (long l : d.lines()) sj.add(String.valueOf(l));
                    if (d.lines().length > 0 && d.count() > d.lines().length) sj.add("…");
                    x.createCell(3).setCellValue(d.lines().length > 0 ? sj.toString()
                            : r.allowDuplicateKeys ? "not tracked: rows sharing a key are consolidated (expected); see the source rows of the key"
                            : "not tracked for this input (e.g. Excel)");
                }
            }
            wb.write(out);
        }
    }

    /** Schema changes of the feed: from the review counts when given (with review state), else from the result. */
    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> schemaRows(DiffResult r, Map<String, Object> reviewSums) {
        if (reviewSums != null && reviewSums.get("schema") instanceof List<?> l) return (List<Map<String, Object>>) l;
        List<Map<String, Object>> out = new ArrayList<>();
        for (String c : r.columnsOnlyInA) out.add(new LinkedHashMap<>(Map.of("column", c, "change", "MISSING_IN_TEST_RUN", "severity", "ERROR", "counted", true)));
        for (String c : r.columnsOnlyInB) out.add(new LinkedHashMap<>(Map.of("column", c, "change", "NEW_IN_TEST_RUN", "severity", "WARNING", "counted", false)));
        return out;
    }

    private static String changeTxt(Object change) {
        return "MISSING_IN_TEST_RUN".equals(change) ? "in the baseline, missing from the test run" : "NEW_IN_TEST_RUN".equals(change) ? "new in the test run" : str(change);
    }

    private static String reviewTxt(Object annotation) {
        if (!(annotation instanceof Map<?, ?> a)) return "UNREVIEWED";
        return a.get("status") + (a.get("author") == null ? "" : " by " + a.get("author")) + (a.get("comment") == null ? "" : ": " + a.get("comment"));
    }

    /**
     * "Causes": what drove the change, as on the overview. A feed with linked detail rows (a portfolio with trades):
     * the drivers of the whole feed (or the exported scope), then per changed row (up to 500), with rows, measure delta,
     * share of the change and review state. Any other feed: its rows with issues grouped by root cause / driver.
     */
    @SuppressWarnings("unchecked")
    private static void causesSheet(Workbook wb, Styles st, ReconJob job, String feed, ResultViews.Scope scope, List<Entry> rows, ReconGraph graph) {
        Sheet sh = sheet(wb, "Causes");
        text(sh, 0, st.head, "scope", "linked dataset", "driver id", "kind", "cause", "rows", "measure", "measure delta", "share of gross change %",
                "review", "unexplained rows", "rows with issues");
        int ri = 1;
        List<ReconSetup.Link> detail = job.setup.linksFrom(feed).stream().filter(l -> !graph.isLookup(l) && job.result(l.to) != null).toList();
        if (!detail.isEmpty()) {
            List<Entry> changed = rows.stream().filter(e -> e.kind() == Kind.DIFF).toList();
            for (ReconSetup.Link l : detail) {
                ri = causeRows(sh, st, ri, scope.all() ? "Whole feed" : "Exported scope", job, graph.explainLink(l, scope.all() ? null : rows, null));
                int n = 0;
                for (Entry e : changed) {
                    if (ri >= MAX_ROWS || ++n > 500) break;
                    Map<String, Object> le = graph.explainLink(l, List.of(e), null);
                    ri = causeRows(sh, st, ri, job.setup.feed(feed).config.name + " " + ResultViews.display(e.key()), job, le);
                }
            }
            return;
        }
        // no detail rows below: bucket this feed's rows by their driver
        DiffResult r = job.result(feed);
        ResultIndex ix = job.index(feed);
        String measure = null;
        for (String c : List.of("rwa", "capital_requirement", "ead", "pse", "exposure", "amount", "value", "mtm")) {
            int i = r.compareColumns.indexOf(c);
            if (i >= 0 && r.hasTotal(i)) { measure = c; break; }
        }
        if (measure == null) for (int i = 0; i < r.compareColumns.size(); i++) if (r.hasTotal(i)) { measure = r.compareColumns.get(i); break; }
        Map<String, Object[]> buckets = new LinkedHashMap<>();       // id -> {label, count, delta, Counter}
        BigDecimal total = BigDecimal.ZERO;
        for (Entry e : rows) {
            if (!e.hasIssue()) continue;
            String[] c = graph.causeLabel(feed, e);
            Object[] b = buckets.computeIfAbsent(str(c[0]), k -> new Object[]{c[1], 0, BigDecimal.ZERO, new ReviewSnapshot.Counter()});
            b[1] = (Integer) b[1] + 1;
            BigDecimal d = measure == null ? null : ix.delta(e, measure);
            if (d != null) { b[2] = ((BigDecimal) b[2]).add(d); total = total.add(d); }
            ((ReviewSnapshot.Counter) b[3]).add(graph.effective(feed, e));
        }
        BigDecimal gross = BigDecimal.ZERO;
        for (Object[] b : buckets.values()) gross = gross.add(((BigDecimal) b[2]).abs());
        final BigDecimal tot = gross;
        final String m = measure;
        List<Map.Entry<String, Object[]>> sorted = new ArrayList<>(buckets.entrySet());
        sorted.sort(Comparator.comparing((Map.Entry<String, Object[]> x) -> ((BigDecimal) x.getValue()[2]).abs()).reversed());
        for (var x : sorted) {
            if (ri >= MAX_ROWS) break;
            Object[] b = x.getValue();
            Map<String, Object> rv = ((ReviewSnapshot.Counter) b[3]).json();
            Row y = sh.createRow(ri++);
            y.createCell(0).setCellValue(scope.all() ? "Whole feed" : "Exported scope");
            y.createCell(1).setCellValue("");
            y.createCell(2).setCellValue(x.getKey());
            y.createCell(3).setCellValue(kindOf(x.getKey()));
            y.createCell(4).setCellValue(str(b[0]));
            y.createCell(5).setCellValue((Integer) b[1]);
            y.createCell(6).setCellValue(m == null ? "" : m);
            num(y, 7, m == null ? null : CellComparer.plain((BigDecimal) b[2]), st.number);
            num(y, 8, m == null ? null : ResultViews.shareOfGross((BigDecimal) b[2], tot), st.number);
            y.createCell(9).setCellValue(((Number) rv.get("unexplained")).longValue() == 0 ? "all explained" : "not fully explained");
            num(y, 10, rv.get("unexplained"), st.integer);
            num(y, 11, rv.get("rowsWithIssues"), st.integer);
        }
    }

    @SuppressWarnings("unchecked")
    private static int causeRows(Sheet sh, Styles st, int ri, String scope, ReconJob job, Map<String, Object> le) {
        List<Map<String, Object>> drivers = (List<Map<String, Object>>) le.get("drivers");
        if (drivers == null) return ri;
        Map<String, Object> rec = (Map<String, Object>) le.get("reconciliation");
        BigDecimal pd = rec == null ? null : CellComparer.parse(str(rec.get("parentDelta")));
        String measure = str(le.get("measure"));
        for (Map<String, Object> d : drivers) {
            if (ri >= MAX_ROWS) break;
            Row y = sh.createRow(ri++);
            y.createCell(0).setCellValue(scope);
            y.createCell(1).setCellValue(str(le.get("feedName")));
            y.createCell(2).setCellValue(str(d.get("driverId")));
            y.createCell(3).setCellValue(str(d.get("kind")));
            y.createCell(4).setCellValue(str(d.get("label")));
            num(y, 5, d.get("count"), st.integer);
            y.createCell(6).setCellValue(measure);
            num(y, 7, d.get("measureDelta"), st.number);
            num(y, 8, d.get("sharePct"), st.number);
            Map<String, Object> an = (Map<String, Object>) d.get("annotation");
            Map<String, Object> rv = (Map<String, Object>) d.get("review");
            long un = rv == null ? -1 : ((Number) rv.get("unexplained")).longValue();
            y.createCell(9).setCellValue(an != null ? str(an.get("status")) + " (" + str(an.get("via")).toLowerCase(Locale.ROOT) + ")"
                    : un == 0 ? "all explained" : un > 0 ? "not fully explained" : "");
            if (rv != null) { num(y, 10, rv.get("unexplained"), st.integer); num(y, 11, rv.get("rowsWithIssues"), st.integer); }
        }
        return ri;
    }

    private static String kindOf(String driverId) {
        if (driverId == null || driverId.isEmpty()) return "";
        if (driverId.startsWith("REF:")) return "REFERENCE_CHANGE";
        if (driverId.startsWith("MIXED:")) return "MIXED";
        if (driverId.startsWith("OWN:")) return "OWN_CHANGE";
        if (driverId.startsWith("LINKED:")) return "LINKED_CHANGE";
        if (driverId.startsWith("MOVED:")) return "MOVED";
        return driverId;
    }

    /** status, review, via, comment, ticket, author, at, rule, root cause label, driver id. Returns the next column. */
    private static int reviewCells(Row x, int ci, String feed, Entry e, ReconGraph graph) {
        x.createCell(ci++).setCellValue(e.kind() == Kind.EQUAL && e.duplicate() ? "DUPLICATE" : e.kind().name() + (e.duplicate() ? " (duplicate key)" : ""));
        ReviewSnapshot.Effective ef = graph.effective(feed, e);
        ReviewEvent a = ef == null ? null : ef.annotation();
        x.createCell(ci++).setCellValue(ef == null ? "UNREVIEWED" : ef.status());
        x.createCell(ci++).setCellValue(ef == null ? "" : ef.via());
        x.createCell(ci++).setCellValue(a == null ? (ef != null && "CHILDREN".equals(ef.via()) ? "all linked detail rows reviewed" : "") : str(a.comment));
        x.createCell(ci++).setCellValue(a == null ? "" : str(a.ticket));
        x.createCell(ci++).setCellValue(a == null ? "" : str(a.author));
        x.createCell(ci++).setCellValue(a == null ? "" : str(a.at));
        x.createCell(ci++).setCellValue(a == null ? "" : str(a.ruleId));
        String[] cause = graph.causeLabel(feed, e);
        x.createCell(ci++).setCellValue(str(cause[1]));
        x.createCell(ci++).setCellValue(str(cause[0]));
        return ci;
    }

    private static void side(Workbook wb, Styles st, String title, DiffResult r, List<String> headers, List<Entry> rows, Kind kind,
                             String feed, ReconGraph graph, String[] reviewCols) {
        Sheet sh = sheet(wb, title);
        List<String> h = new ArrayList<>(r.keyColumns);
        h.addAll(Arrays.asList(reviewCols));
        h.addAll(headers);
        text(sh, 0, st.head, h.toArray(new String[0]));
        boolean[] numeric = new boolean[headers.size()];
        for (int i = 0; i < headers.size(); i++) {
            int ci = r.compareColumns.indexOf(headers.get(i));
            numeric[i] = ci >= 0 && r.numeric[ci];
        }
        int ri = 1;
        for (Entry e : rows) {
            if (ri >= MAX_ROWS) break;
            if (e.kind() != kind) continue;
            Row x = sh.createRow(ri++);
            int ci = 0;
            for (String v : e.keyValues()) x.createCell(ci++).setCellValue(v);
            ci = reviewCells(x, ci, feed, e, graph);
            String[] v = e.s().row();
            for (int i = 0; i < v.length; i++) value(x, ci + i, v[i], i < numeric.length && numeric[i], st.number);
        }
    }

    /** A value of a column: a numeric cell when the column is numeric and the value parses, else text. */
    private static Cell value(Row x, int ci, String v, boolean numeric, CellStyle numStyle) {
        Cell c = x.createCell(ci);
        BigDecimal d = numeric && v != null ? CellComparer.parse(v) : null;
        if (d != null) {
            c.setCellValue(d.doubleValue());
            c.setCellStyle(numStyle);
        } else c.setCellValue(v == null ? "" : v);
        return c;
    }

    private static void num(Row x, int ci, Object v, CellStyle style) {
        Cell c = x.createCell(ci);
        if (v == null) return;
        BigDecimal d = v instanceof Number n ? new BigDecimal(n.toString()) : CellComparer.parse(v.toString());
        if (d != null) { c.setCellValue(d.doubleValue()); c.setCellStyle(style); }
        else c.setCellValue(v.toString());
    }

    private static void str(Row x, int ci, Object v) { x.createCell(ci).setCellValue(str(v)); }

    /** Label + value; numbers as numeric cells. */
    private static void mixed(Sheet sh, int idx, Styles st, String label, Object v) {
        Row r = sh.createRow(idx);
        r.createCell(0).setCellValue(label);
        if (v instanceof Number || (v instanceof String s && s.matches("-?\\d+(\\.\\d+)?"))) num(r, 1, v, v instanceof Long || v instanceof Integer ? st.integer : st.number);
        else r.createCell(1).setCellValue(v == null ? "" : String.valueOf(v));
    }

    private static final class Styles {
        final CellStyle head, bad, number, badNumber, integer;

        Styles(Workbook wb) {
            head = wb.createCellStyle();
            Font bold = wb.createFont();
            bold.setBold(true);
            head.setFont(bold);
            head.setFillForegroundColor(IndexedColors.GREY_25_PERCENT.getIndex());
            head.setFillPattern(FillPatternType.SOLID_FOREGROUND);
            bad = wb.createCellStyle();
            bad.setFillForegroundColor(IndexedColors.ROSE.getIndex());
            bad.setFillPattern(FillPatternType.SOLID_FOREGROUND);
            DataFormat df = wb.createDataFormat();
            number = wb.createCellStyle();
            number.setDataFormat(df.getFormat("General"));
            badNumber = wb.createCellStyle();
            badNumber.cloneStyleFrom(bad);
            badNumber.setDataFormat(df.getFormat("General"));
            integer = wb.createCellStyle();
            integer.setDataFormat(df.getFormat("#,##0"));
        }
    }

    private static Sheet sheet(Workbook wb, String name) {
        Sheet s = wb.createSheet(name);
        s.createFreezePane(0, 1);
        for (int i = 0; i < 30; i++) s.setColumnWidth(i, 18 * 256);
        return s;
    }

    private static void text(Sheet sh, int idx, CellStyle style, String... values) {
        Row r = sh.createRow(idx);
        for (int i = 0; i < values.length; i++) {
            Cell c = r.createCell(i);
            c.setCellValue(values[i] == null ? "" : values[i]);
            if (style != null) c.setCellStyle(style);
        }
    }

    private static String str(Object o) { return o == null ? "" : o.toString(); }
}
