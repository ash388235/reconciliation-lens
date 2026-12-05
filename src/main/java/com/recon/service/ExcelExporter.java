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
                for (String k : List.of("rowsWithIssues", "unexplained", "explained", "EXPECTED", "EXPLAINED", "DEFECT", "OPEN", "UNREVIEWED"))
                    if (reviewSums.get(k) != null) mixed(sh, ri++, st, "Review: " + k, reviewSums.get(k));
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
                    x.createCell(3).setCellValue(sj.toString());
                }
            }
            wb.write(out);
        }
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
