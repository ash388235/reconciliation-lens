package com.recon.engine;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class DiffEngineTest {
    @TempDir Path tmp;

    private DiffResult run(String a, String b, FeedConfig cfg, List<String> group, long partBytes) throws IOException {
        Path pa = tmp.resolve("a.csv"), pb = tmp.resolve("b.csv");
        Files.writeString(pa, a);
        Files.writeString(pb, b);
        DiffRequest r = new DiffRequest();
        r.config = cfg;
        r.baseline = pa; r.baselineName = "a.csv";
        r.testrun = pb; r.testrunName = "b.csv";
        r.groupings = new java.util.LinkedHashMap<>();
        if (!group.isEmpty()) r.groupings.put("g", group);
        r.workDir = tmp.resolve("work");
        r.settings.partitionTargetBytes = partBytes;
        return new DiffEngine().run(r);
    }

    private static ColumnRule num(double tol) {
        ColumnRule r = ColumnRule.of(ColumnRule.Type.NUMERIC);
        r.tolerance = tol;
        return r;
    }

    private static int col(DiffResult r, String c) { return r.compareColumns.indexOf(c); }

    @Test
    void countsKeysAndRules() throws IOException {
        String a = "id,name,amt,price,qty,ts\n1,Acme,100.00,10.555,5,x\n2,Globex,200,20,7,x\n3,Initech,300,30,9,x\n";
        String b = "id,name,amt,price,qty,ts\n1,ACME,100.004,10.56,5.9,y\n2,Globex,201,20,7,y\n4,Umbrella,1,1,1,y\n";
        FeedConfig f = new FeedConfig();
        f.name = "t";
        f.keyColumns = List.of("id");
        f.ignoreColumns = List.of("ts");
        ColumnRule name = ColumnRule.of(ColumnRule.Type.TEXT);
        name.caseInsensitive = true;
        f.columns.put("name", name);
        f.columns.put("amt", num(0.01));
        f.columns.put("price", num(0.01));
        ColumnRule qty = num(0);
        qty.ignoreDecimals = true;
        f.columns.put("qty", qty);
        DiffResult r = run(a, b, f, List.of(), 1 << 20);
        assertEquals(3, r.rowsA);
        assertEquals(3, r.rowsB);
        assertEquals(2, r.matchedKeys);
        assertEquals(1, r.onlyInA);
        assertEquals(1, r.onlyInB);
        assertEquals(1, r.matchedWithDiffs);            // only id 2 (amt 200 vs 201)
        assertEquals(1, r.mismatchesPerColumn[col(r, "amt")]);
        assertEquals(0, r.mismatchesPerColumn[col(r, "name")]);
        assertEquals(0, r.mismatchesPerColumn[col(r, "qty")]);
        assertEquals(List.of("ts"), r.columnsIgnored);
        assertEquals("DIFF", r.status());
    }

    @Test
    void percentToleranceAndCompositeKey() throws IOException {
        String a = "r|c|v\nEU|1|1000\nUS|1|1000\n";
        String b = "r|c|v\nEU|1|1004\nUS|1|1006\n";
        FeedConfig f = new FeedConfig();
        f.name = "t";
        f.delimiter = "|";
        f.keyColumns = List.of("r", "c");
        ColumnRule v = num(0);
        v.tolerancePct = 0.5;
        f.columns.put("v", v);
        DiffResult r = run(a, b, f, List.of(), 1 << 20);
        assertEquals(2, r.matchedKeys);
        assertEquals(1, r.matchedWithDiffs);
        assertArrayEquals(new String[]{"US", "1"}, r.diffRows.get(0).keyValues());
    }

    @Test
    void manyPartitionsGiveSameAnswerAsOne() throws IOException {
        StringBuilder a = new StringBuilder("id,grp,v\n"), b = new StringBuilder("id,grp,v\n");
        for (int i = 0; i < 5000; i++) {
            a.append(i).append(",G").append(i % 7).append(',').append(i).append('\n');
            if (i % 100 != 0) b.append(i).append(",G").append(i % 7).append(',').append(i % 50 == 1 ? i + 1 : i).append('\n');
        }
        b.append("99999,G1,5\n");
        FeedConfig f = new FeedConfig();
        f.name = "t";
        f.keyColumns = List.of("id");
        f.columns.put("v", num(0));
        DiffResult one = run(a.toString(), b.toString(), f, List.of("grp"), 1 << 30);
        DiffResult many = run(a.toString(), b.toString(), f, List.of("grp"), 4096);
        assertEquals(1, one.partitions);
        assertTrue(many.partitions > 10);
        for (DiffResult r : List.of(one, many)) {
            assertEquals(50, r.onlyInA);
            assertEquals(1, r.onlyInB);
            assertEquals(100, r.matchedWithDiffs);
            assertEquals(7, r.groups.get(0).size());
        }
        assertEquals(one.groups.get(0).get("G1").withDiffs, many.groups.get(0).get("G1").withDiffs);
        int v = col(one, "v");
        assertEquals(0, one.totalsA[v].compareTo(many.totalsA[v]));
    }

    @Test
    void duplicateKeysAreConsolidated() throws IOException {
        // key (book,cpty) is not unique: compare sets of products and summed / averaged amounts
        String a = "book,cpty,product,amt,rate\nB1,C1,IRS,100,1\nB1,C1,FXFWD,50,3\nB1,C2,IRS,10,1\nB2,C1,CDS,5,1\n";
        String b = "book,cpty,product,amt,rate\nB1,C1,FXFWD,50,3\nB1,C1,IRS,100,1\nB1,C2,IRS,4,1\nB1,C2,IRS,6,1\nB2,C1,CDS,5,1\nB2,C1,TRS,0,3\n";
        FeedConfig f = new FeedConfig();
        f.name = "t";
        f.keyColumns = List.of("book", "cpty");
        f.allowDuplicateKeys = true;
        f.columns.put("amt", num(0));
        ColumnRule rate = num(0);
        rate.aggregate = ColumnRule.Aggregate.AVG;
        f.columns.put("rate", rate);
        DiffResult r = run(a, b, f, List.of(), 1 << 20);
        assertEquals(3, r.matchedKeys);
        // B1|C1: same set {FXFWD; IRS}, same sum -> equal (row order does not matter)
        // B1|C2: sum 10 vs 10 equal, but row_count 1 vs 2 -> diff
        // B2|C1: product {CDS} vs {CDS; TRS} and row_count -> diff
        assertEquals(2, r.matchedWithDiffs);
        assertEquals(2, r.mismatchesPerColumn[col(r, DiffEngine.ROW_COUNT)]);
        assertEquals(1, r.mismatchesPerColumn[col(r, "product")]);
        assertEquals(0, r.mismatchesPerColumn[col(r, "amt")]);
        assertEquals(1, r.mismatchesPerColumn[col(r, "rate")]);   // B2|C1: avg 1 vs avg (1+3)/2 = 2
        assertEquals("DIFF", r.status());
    }

    /** A European CSV (decimal comma) against an Excel file of the same data: typed numbers are numbers, no false diffs. */
    @Test
    void europeanCsvVersusExcelTypedNumbers() throws Exception {
        Path pa = tmp.resolve("base.csv"), pb = tmp.resolve("test.xlsx");
        Files.writeString(pa, "account;price;notional;qty\nA1;101,25;3.000.000,99;300\nA2;1.234,50;50000,00;6\n");
        try (org.apache.poi.xssf.usermodel.XSSFWorkbook wb = new org.apache.poi.xssf.usermodel.XSSFWorkbook();
             java.io.OutputStream os = Files.newOutputStream(pb)) {
            var sh = wb.createSheet("data");
            Object[][] rows = {{"account", "price", "notional", "qty"}, {"A1", 101.25, 3000000.99, 300}, {"A2", 1234.5, 50000, 6}};
            for (int i = 0; i < rows.length; i++) {
                var row = sh.createRow(i);
                for (int j = 0; j < rows[i].length; j++) {
                    Object v = rows[i][j];
                    if (v instanceof Number n) row.createCell(j).setCellValue(n.doubleValue()); else row.createCell(j).setCellValue((String) v);
                }
            }
            wb.write(os);
        }
        FeedConfig f = new FeedConfig();
        f.name = "eu";
        f.delimiter = ";";
        f.decimalSeparator = ",";
        f.keyColumns = List.of("account");
        for (String c : List.of("price", "notional", "qty")) f.columns.put(c, num(0));
        DiffRequest r = new DiffRequest();
        r.config = f;
        r.baseline = pa; r.baselineName = "base.csv";
        r.testrun = pb; r.testrunName = "test.xlsx";
        r.groupings = new java.util.LinkedHashMap<>();
        r.workDir = tmp.resolve("work");
        DiffResult res = new DiffEngine().run(r);
        assertEquals("MATCH", res.status(), "diff rows: " + res.diffRows.size());
        assertEquals("CLEAN", res.dataQuality());
        assertEquals(0, res.totalsA[col(res, "notional")].compareTo(res.totalsB[col(res, "notional")]));
        assertEquals(0, new java.math.BigDecimal("3050000.99").compareTo(res.totalsB[col(res, "notional")]));
    }
}
