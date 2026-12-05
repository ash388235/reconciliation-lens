package com.recon.service;

import com.recon.engine.DiffResult;
import com.recon.service.ResultIndex.Entry;
import com.recon.service.ResultIndex.Kind;
import org.apache.poi.ss.usermodel.*;
import org.apache.poi.xssf.streaming.SXSSFWorkbook;

import java.io.IOException;
import java.io.OutputStream;
import java.util.*;

/** Streams a reconciliation report for one feed (optionally one drill-down scope) to .xlsx. */
public final class ExcelExporter {
    private static final int MAX_ROWS = 1_048_000;

    private ExcelExporter() {}

    public static void write(ReconJob job, String feed, ResultViews.Scope scope, String scopeLabel, OutputStream out) throws IOException {
        ResultIndex ix = job.index(feed);
        DiffResult r = ix.result();
        try (SXSSFWorkbook wb = new SXSSFWorkbook(200)) {
            CellStyle head = wb.createCellStyle();
            Font bold = wb.createFont();
            bold.setBold(true);
            head.setFont(bold);
            head.setFillForegroundColor(IndexedColors.GREY_25_PERCENT.getIndex());
            head.setFillPattern(FillPatternType.SOLID_FOREGROUND);
            CellStyle bad = wb.createCellStyle();
            bad.setFillForegroundColor(IndexedColors.ROSE.getIndex());
            bad.setFillPattern(FillPatternType.SOLID_FOREGROUND);

            Map<String, Object> s = ResultViews.summary(ix, scope);
            Sheet sh = sheet(wb, "Summary");
            int ri = 0;
            row(sh, ri++, head, "Reconciliation", job.setup.name);
            row(sh, ri++, null, "Feed", r.feedName);
            if (scopeLabel != null) row(sh, ri++, null, "Scope", scopeLabel);
            // audit / reproducibility: who ran it, which version, on exactly which inputs
            row(sh, ri++, null, "Reconciliation id", job.id);
            row(sh, ri++, null, "Run by", str(job.runBy));
            row(sh, ri++, null, "Started", str(job.started));
            row(sh, ri++, null, "Finished", str(job.finished));
            row(sh, ri++, null, "App version", str(job.appVersion));
            if (job.setup.template != null) row(sh, ri++, null, "Template", job.setup.template + " v" + job.setup.templateVersion);
            ReconJob.FeedState fs = job.feeds.get(feed);
            if (fs != null) {
                for (var side : List.of(Map.entry("Baseline", Optional.ofNullable(fs.baseline)), Map.entry("Test run", Optional.ofNullable(fs.testrun)))) {
                    if (side.getValue().isEmpty()) continue;
                    ReconJob.SourceInfo si = side.getValue().get();
                    row(sh, ri++, null, side.getKey() + " file", str(si.fileName));
                    row(sh, ri++, null, side.getKey() + " location", str(si.location));
                    row(sh, ri++, null, side.getKey() + " bytes", String.valueOf(si.bytes));
                    row(sh, ri++, null, side.getKey() + " modified", str(si.modifiedAt));
                    row(sh, ri++, null, side.getKey() + " SHA-256", str(si.sha256));
                }
            }
            row(sh, ri++, null, "Exported at", java.time.Instant.now().toString());
            for (var e : s.entrySet()) {
                if (e.getKey().equals("columns")) continue;
                row(sh, ri++, null, e.getKey(), String.valueOf(e.getValue()));
            }

            sh = sheet(wb, "Columns");
            row(sh, 0, head, "column", "rule", "mismatches", "match %", "total baseline", "total test run", "total diff", "total diff %");
            ri = 1;
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> cols = (List<Map<String, Object>>) s.get("columns");
            for (Map<String, Object> c : cols)
                row(sh, ri++, null, str(c.get("column")), str(c.get("rule")), str(c.get("mismatches")), str(c.get("matchPct")),
                        str(c.get("totalA")), str(c.get("totalB")), str(c.get("totalDiff")), str(c.get("totalDiffPct")));

            List<Entry> rows = ResultViews.rows(ix, scope);

            sh = sheet(wb, "Differences");
            List<String> h = new ArrayList<>(r.keyColumns);
            h.add("diff columns");
            for (String c : r.compareColumns) { h.add(c + " [A]"); h.add(c + " [B]"); }
            row(sh, 0, head, h.toArray(new String[0]));
            ri = 1;
            int k = r.keyColumns.size();
            for (Entry e : rows) {
                if (ri >= MAX_ROWS) break;
                if (e.kind() != Kind.DIFF) continue;
                var d = e.d();
                Row x = sh.createRow(ri++);
                int ci = 0;
                for (String v : d.keyValues()) x.createCell(ci++).setCellValue(v);
                StringJoiner names = new StringJoiner(", ");
                Set<Integer> mm = new HashSet<>();
                for (int i : d.mismatch()) { mm.add(i); names.add(r.compareColumns.get(i)); }
                x.createCell(ci).setCellValue(names.toString());
                for (int i = 0; i < d.a().length; i++) {
                    Cell a = x.createCell(k + 1 + 2 * i), b = x.createCell(k + 2 + 2 * i);
                    a.setCellValue(d.a()[i]);
                    b.setCellValue(d.b()[i]);
                    if (mm.contains(i)) { a.setCellStyle(bad); b.setCellStyle(bad); }
                }
            }

            sh = sheet(wb, "Cell Diffs");
            List<String> h2 = new ArrayList<>(r.keyColumns);
            h2.addAll(List.of("column", "baseline", "test run", "difference", "difference %"));
            row(sh, 0, head, h2.toArray(new String[0]));
            ri = 1;
            outer:
            for (Entry e : rows) {
                if (e.kind() != Kind.DIFF) continue;
                for (Map<String, Object> c : ix.changes(e)) {
                    if (ri >= MAX_ROWS) break outer;
                    List<String> v = new ArrayList<>(Arrays.asList(e.keyValues()));
                    v.add(str(c.get("column"))); v.add(str(c.get("a"))); v.add(str(c.get("b")));
                    v.add(str(c.get("delta"))); v.add(str(c.get("pct")));
                    row(sh, ri++, null, v.toArray(new String[0]));
                }
            }

            side(wb, head, "Only In Baseline", r.headersA, rows, Kind.ONLY_A);
            side(wb, head, "Only In Test Run", r.headersB, rows, Kind.ONLY_B);

            if (scope.groups() == null) {
                sh = sheet(wb, "Duplicate Keys");
                row(sh, 0, head, "side", "key", "occurrences");
                ri = 1;
                for (DiffResult.DuplicateKey d : r.duplicates) row(sh, ri++, null, d.side(), d.key(), String.valueOf(d.count()));
            }
            wb.write(out);
        }
    }

    private static void side(Workbook wb, CellStyle head, String title, List<String> headers, List<Entry> rows, Kind kind) {
        Sheet sh = sheet(wb, title);
        row(sh, 0, head, headers.toArray(new String[0]));
        int ri = 1;
        for (Entry e : rows) {
            if (ri >= MAX_ROWS) break;
            if (e.kind() == kind) row(sh, ri++, null, e.s().row());
        }
    }

    private static Sheet sheet(Workbook wb, String name) {
        Sheet s = wb.createSheet(name);
        s.createFreezePane(0, 1);
        for (int i = 0; i < 30; i++) s.setColumnWidth(i, 18 * 256);
        return s;
    }

    private static void row(Sheet sh, int idx, CellStyle style, String... values) {
        Row r = sh.createRow(idx);
        for (int i = 0; i < values.length; i++) {
            Cell c = r.createCell(i);
            c.setCellValue(values[i] == null ? "" : values[i]);
            if (style != null) c.setCellStyle(style);
        }
    }

    private static String str(Object o) { return o == null ? "" : o.toString(); }
}
