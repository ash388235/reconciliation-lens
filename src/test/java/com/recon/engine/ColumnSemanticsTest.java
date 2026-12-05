package com.recon.engine;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/** M1 numeric semantics, M2 data quality, M3 typed columns, M8 rollups. */
class ColumnSemanticsTest {
    @TempDir Path tmp;

    // ------------------------------------------------------------------ helpers
    private Path file(String name, String content) throws IOException {
        return file(name, content, StandardCharsets.UTF_8);
    }

    private Path file(String name, String content, Charset cs) throws IOException {
        Path p = tmp.resolve(name);
        Files.write(p, content.getBytes(cs));
        return p;
    }

    private DiffResult run(FeedConfig cfg, Path a, Path b) throws IOException {
        DiffRequest r = new DiffRequest();
        r.config = cfg;
        r.baseline = a; r.baselineName = a.getFileName().toString();
        r.testrun = b; r.testrunName = b.getFileName().toString();
        r.workDir = tmp.resolve("work");
        return new DiffEngine().run(r);
    }

    /** Diff of two one-column files: id,v with one row per pair; returns the result. */
    private DiffResult pairs(FeedConfig cfg, String[][] pairs) throws IOException {
        String d = cfg.delimiter == null || cfg.delimiter.equals("auto") ? "," : cfg.delimiter;
        StringBuilder a = new StringBuilder("id" + d + "v\n"), b = new StringBuilder("id" + d + "v\n");
        for (int i = 0; i < pairs.length; i++) {
            a.append("k").append(i).append(d).append(pairs[i][0]).append('\n');
            b.append("k").append(i).append(d).append(pairs[i][1]).append('\n');
        }
        return run(cfg, file("a" + UUID.randomUUID() + ".csv", a.toString()), file("b" + UUID.randomUUID() + ".csv", b.toString()));
    }

    private static FeedConfig feed(ColumnRule v) {
        FeedConfig f = new FeedConfig();
        f.name = "t";
        f.delimiter = "|";
        f.keyColumns = new ArrayList<>(List.of("id"));
        f.columns.put("v", v);
        return f;
    }

    private static ColumnRule num() { return ColumnRule.of(ColumnRule.Type.NUMERIC); }

    /** Keys (k0, k1, ...) whose v cell mismatched. */
    private static Set<String> mismatched(DiffResult r) {
        Set<String> s = new TreeSet<>();
        for (DiffResult.RowDiff d : r.diffRows) s.add(d.keyValues()[0]);
        return s;
    }

    private static boolean eq(ColumnRule rule, FeedConfig f, String a, String b) {
        return new CellComparer(f, rule, "v").equal(a, b);
    }

    private static boolean eq(ColumnRule rule, String a, String b) {
        return eq(rule, new FeedConfig(), a, b);
    }

    // ------------------------------------------------------------------ M1 numbers
    @Test
    void europeanDecimals() throws IOException {
        FeedConfig f = feed(num());
        f.delimiter = ";";
        f.decimalSeparator = ",";                     // thousands defaults to "."
        DiffResult r = pairs(f, new String[][]{
                {"1.234,56", "1234,56"},              // k0 match
                {"1,5", "1,50"},                      // k1 match
                {"1,5", "15"},                        // k2 mismatch
                {"-1.000.000,00", "-1000000"},        // k3 match
                {"1.23,4", "123,4"},                  // k4 bad grouping on A: parse error, mismatch
        });
        assertEquals(Set.of("k2", "k4"), mismatched(r));
        assertEquals(1, r.parseErrorsA[0]);
        assertEquals(0, r.parseErrorsB[0]);
        assertEquals("ERRORS", r.dataQuality());
        assertTrue(r.columnRules.get(0).contains("decimal ','"), r.columnRules.get(0));
        // detail values are shown in canonical form so deltas can be computed downstream
        DiffResult.RowDiff k2 = r.diffRows.stream().filter(d -> d.keyValues()[0].equals("k2")).findFirst().orElseThrow();
        assertEquals("1.5", k2.a()[0]);
        assertEquals("15", k2.b()[0]);
        // totals respect the format: 1234.56 + 1.5 + 1.5 - 1000000 (A's unparseable value is excluded)
        assertEquals(0, new java.math.BigDecimal("-998762.44").compareTo(r.totalsA[0]));
    }

    @Test
    void decimalCommaIsNeverReadAsThousandsByDefault() throws IOException {
        // acceptance test 13: default '.' separator, "1,5" vs "1.5" is a parse error, never 15
        DiffResult r = pairs(feed(num()), new String[][]{{"\"1,5\"", "1.5"}, {"\"1,5\"", "15"}, {"\"1,234.5\"", "1234.50"}});
        assertEquals(Set.of("k0", "k1"), mismatched(r));
        assertEquals(2, r.parseErrorsA[0]);
        assertEquals(2, r.parseErrorSamples.size());
        DiffResult.ParseError e = r.parseErrorSamples.get(0);
        assertEquals("baseline", e.side());
        assertEquals("v", e.column());
        assertEquals("1,5", e.value());
        assertTrue(e.line() == 2 || e.line() == 3, "line " + e.line());
        assertNull(CellComparer.parse("1,5"));
        assertEquals(0, new java.math.BigDecimal("1234.5").compareTo(CellComparer.parse("1,234.5")));
    }

    /** An averaged / min / max column has no total over rows (so it is never a headline measure); a summed one does. */
    @Test
    void averagedColumnsHaveNoRollup() {
        ColumnRule r = ColumnRule.of(ColumnRule.Type.NUMERIC);
        assertEquals(ColumnRule.Rollup.SUM, r.effectiveRollup("qty"));
        r.aggregate = ColumnRule.Aggregate.AVG;
        assertEquals(ColumnRule.Rollup.NONE, r.effectiveRollup("price_avg"));
        r.aggregate = ColumnRule.Aggregate.MAX;
        assertEquals(ColumnRule.Rollup.NONE, r.effectiveRollup("qty"));
        r.rollup = ColumnRule.Rollup.SUM;
        assertEquals(ColumnRule.Rollup.SUM, r.effectiveRollup("qty"), "explicit rollup wins");
    }

    @Test
    void numberEdgeCases() {
        ColumnRule n = num();
        assertTrue(eq(n, "1e3", "1000"));
        assertTrue(eq(n, "-0", "0"));
        assertTrue(eq(n, "+5", "5"));
        assertTrue(eq(n, "(12.5)", "-12.5"));
        assertTrue(eq(n, "5%", "5"));
        assertTrue(eq(n, " 1,234,567.10 ", "1234567.1"));
        assertTrue(eq(n, "123456789012345678901234567890.123456789", "123456789012345678901234567890.123456789000"));
        assertFalse(eq(n, "123456789012345678901234567890.123456789", "123456789012345678901234567890.123456788"));
        assertFalse(eq(n, "1,5", "15"));
        assertFalse(eq(n, "12,34", "1234"));
        FeedConfig strict = new FeedConfig();
        strict.parenthesesNegative = false;
        strict.allowPercent = false;
        assertFalse(eq(n, strict, "(12.5)", "-12.5"));
        assertFalse(eq(n, strict, "5%", "5"));
        // unparseable values only match identical text
        assertTrue(eq(n, "abc", " abc "));
        assertFalse(eq(n, "abc", "ABC"));
        // Swiss and space grouping
        FeedConfig ch = new FeedConfig();
        ch.thousandsSeparator = "'";
        assertTrue(eq(n, ch, "1'234'567.5", "1234567.5"));
        FeedConfig sp = new FeedConfig();
        sp.decimalSeparator = ",";
        sp.thousandsSeparator = " ";
        assertTrue(eq(n, sp, "1 234,5", "1234,5"));
        assertTrue(eq(n, sp, "1 234,5", "1234,5"));
        FeedConfig bad = new FeedConfig();
        bad.thousandsSeparator = ".";
        assertThrows(IllegalArgumentException.class, () -> new CellComparer(bad, n, "v"));
    }

    @Test
    void columnOverridesFeedFormat() {
        FeedConfig f = new FeedConfig();
        f.decimalSeparator = ",";
        ColumnRule dot = num();
        dot.decimalSeparator = ".";
        assertTrue(eq(dot, f, "1,234.5", "1234.5"));
        assertTrue(eq(num(), f, "1.234,5", "1234,5"));
    }

    @Test
    void nullTokens() throws IOException {
        ColumnRule n = num();
        assertTrue(eq(n, "NULL", ""));
        assertTrue(eq(n, "null", "N/A"));
        assertTrue(eq(n, "nan", "NaN"));
        assertFalse(eq(n, "NULL", "0"));
        assertFalse(eq(n, "-", ""));              // "-" is not a null token by default: parse error, mismatch
        ColumnRule dash = num();
        dash.nullTokens = List.of("-", "#N/A");
        assertTrue(eq(dash, "-", ""));
        assertTrue(eq(dash, "#n/a", "-"));
        FeedConfig f = feed(num());
        f.nullTokens = List.of("NULL", "-");
        DiffResult r = pairs(f, new String[][]{{"-", "NULL"}, {"N/A", ""}});
        assertEquals(Set.of("k1"), mismatched(r));    // N/A is no longer a null token for this feed
        assertEquals(1, r.parseErrorsA[0]);
        assertEquals(0, r.parseErrorsB[0]);
    }

    @Test
    void blankVersusZero() {
        ColumnRule n = num();
        assertFalse(eq(n, "", "0"));
        assertTrue(eq(n, "", ""));
        ColumnRule z = num();
        z.nullAsZero = true;
        assertTrue(eq(z, "", "0"));
        assertTrue(eq(z, "NULL", "0.00"));
        assertFalse(eq(z, "", "0.01"));
        FeedConfig f = new FeedConfig();
        f.nullAsZero = true;
        assertTrue(eq(n, f, "", "0"));
        z.nullAsZero = false;                          // column overrides the feed
        assertFalse(eq(z, f, "", "0"));
    }

    @Test
    void toleranceAnyVersusAll() {
        ColumnRule r = num();
        r.tolerance = 1;
        r.tolerancePct = 0.5;
        assertTrue(eq(r, "100", "100.8"));            // within abs only
        assertTrue(eq(r, "1000", "1004"));            // within pct only
        assertFalse(eq(r, "1000", "1006"));           // neither
        r.toleranceMode = ColumnRule.ToleranceMode.ALL;
        assertFalse(eq(r, "100", "100.8"));
        assertFalse(eq(r, "1000", "1004"));
        assertTrue(eq(r, "1000", "1000.9"));          // within both
        assertTrue(new CellComparer(new FeedConfig(), r, "v").describe().contains("and 0.5%"));
        FeedConfig f = new FeedConfig();
        f.toleranceMode = ColumnRule.ToleranceMode.ALL;
        r.toleranceMode = null;
        assertFalse(eq(r, f, "100", "100.8"));
        // pct only: ALL behaves like pct
        ColumnRule p = num();
        p.tolerancePct = 1.0;
        p.toleranceMode = ColumnRule.ToleranceMode.ALL;
        assertTrue(eq(p, "100", "101"));
        assertFalse(eq(p, "100", "101.5"));
        // pct base: baseline vs max(|a|,|b|)
        ColumnRule m = num();
        m.tolerancePct = 10.0;
        assertFalse(eq(m, "100", "111"));             // 11% of baseline
        m.tolerancePctBase = ColumnRule.PctBase.MAX;
        assertTrue(eq(m, "100", "111"));              // 9.9% of 111
        assertFalse(eq(m, "0", "1"));
    }

    @Test
    void roundingModes() {
        ColumnRule r = num();
        r.round = 0;
        assertFalse(eq(r, "2.5", "2"));               // HALF_UP: 3 vs 2
        r.roundingMode = ColumnRule.Rounding.HALF_EVEN;
        assertTrue(eq(r, "2.5", "2"));
        assertTrue(eq(r, "3.5", "4"));
        r.roundingMode = ColumnRule.Rounding.DOWN;
        assertTrue(eq(r, "2.9", "2"));
        assertTrue(eq(r, "-2.9", "-2"));
        FeedConfig f = new FeedConfig();
        f.roundingMode = ColumnRule.Rounding.HALF_EVEN;
        r.roundingMode = null;
        assertTrue(eq(r, f, "2.5", "2"));
        r.round = 2;
        assertTrue(new CellComparer(f, r, "v").describe().contains("round 2 half_even"));
    }

    @Test
    void parseErrorsAreCountedAndNeverSilentlyMatched() throws IOException {
        FeedConfig f = feed(num());
        DiffResult r = pairs(f, new String[][]{{"abc", "abc"}, {"abc", "1"}, {"1", "#REF!"}, {"2", "2"}});
        assertEquals(Set.of("k1", "k2"), mismatched(r));
        assertEquals(2, r.parseErrorsA[0]);
        assertEquals(2, r.parseErrorsB[0]);
        assertEquals(4, r.parseErrorSamples.size());
        assertEquals("ERRORS", r.dataQuality());
        @SuppressWarnings("unchecked")
        Map<String, Map<String, Long>> by = (Map<String, Map<String, Long>>) r.dataQualitySummary().get("parseErrorsByColumn");
        assertEquals(Map.of("A", 2L, "B", 2L), by.get("v"));
    }

    // ------------------------------------------------------------------ M2 data quality
    @Test
    void raggedRowsAreRecordedWithLineNumbers() throws IOException {
        Path a = file("a.csv", "id,x,y\n1,a,b\n2,a\n3,a,b,c\n4,a,b\n");
        Path b = file("b.csv", "id,x,y\n1,a,b\n2,a,\n3,a,b\n4,a,b\n");
        FeedConfig f = new FeedConfig();
        f.name = "t";
        f.keyColumns = List.of("id");
        DiffResult r = run(f, a, b);
        assertEquals(2, r.badRowsA);
        assertEquals(0, r.badRowsB);
        assertEquals(List.of(new DiffResult.BadRow("baseline", 3, 2, 3), new DiffResult.BadRow("baseline", 4, 4, 3)), r.badRows);
        assertEquals("ERRORS", r.dataQuality());
        assertEquals(0, r.matchedWithDiffs);           // padded / truncated rows are still compared
    }

    @Test
    void duplicateKeysInUniqueModeAreFlagged() throws IOException {
        // the review's edge case: key 5 has 7 and 8 on the baseline, 7 on the test run
        Path a = file("a.csv", "id,v\n1,1\n5,7\n2,2\n5,8\n");
        Path b = file("b.csv", "id,v\n1,1\n2,2\n5,7\n");
        FeedConfig f = feed(num());
        f.delimiter = ",";
        DiffResult r = run(f, a, b);
        assertEquals(1, r.duplicateKeysA);
        assertEquals(1, r.matchedDuplicateKeys);
        assertEquals("DIFF", r.status());
        assertEquals("WARNINGS", r.dataQuality());
        DiffResult.DuplicateKey d = r.duplicates.get(0);
        assertEquals("baseline", d.side());
        assertEquals("5", d.key());
        assertEquals(2, d.count());
        assertArrayEquals(new long[]{3, 5}, d.lines());
        DiffResult.RowDiff k5 = r.equalRows.stream().filter(x -> x.keyValues()[0].equals("5")).findFirst().orElseThrow();
        assertTrue(k5.duplicate());
        assertTrue(r.equalRows.stream().filter(x -> !x.keyValues()[0].equals("5")).noneMatch(DiffResult.RowDiff::duplicate));
        // switching on "key is not unique" consolidates and compares row_count
        f.allowDuplicateKeys = true;
        DiffResult c = run(f, a, b);
        assertEquals("CLEAN", c.dataQuality());
        assertEquals(1, c.matchedWithDiffs);
        int rc = c.compareColumns.indexOf(DiffEngine.ROW_COUNT);
        assertArrayEquals(new int[]{0, rc}, c.diffRows.get(0).mismatch());
    }

    @Test
    void blankKeysAreCounted() throws IOException {
        Path a = file("a.csv", "id,v\n,1\n2,2\n");
        Path b = file("b.csv", "id,v\n2,2\n");
        FeedConfig f = feed(num());
        f.delimiter = ",";
        DiffResult r = run(f, a, b);
        assertEquals(1, r.blankKeysA);
        assertEquals("WARNINGS", r.dataQuality());
    }

    @Test
    void latin1FileIsDetected() throws IOException {
        Charset cp1252 = Charset.forName("windows-1252");
        Path a = file("a.csv", "id,name,amt\n1,Café,10\n2,Zürich €,20\n", cp1252);
        Path b = file("b.csv", "id,name,amt\n1,Café,10\n2,Zürich €,20\n", StandardCharsets.UTF_8);
        FeedConfig f = new FeedConfig();
        f.name = "t";
        f.keyColumns = List.of("id");
        assertEquals("auto", f.encoding);
        DiffResult r = run(f, a, b);
        assertEquals("MATCH", r.status());
        assertEquals("windows-1252", r.encodingA);
        assertEquals("UTF-8", r.encodingB);
        // explicit, wrong encoding: the error names the file and the line
        f.encoding = "UTF-8";
        IOException e = assertThrows(IOException.class, () -> run(f, a, b));
        assertTrue(e.getMessage().contains("a.csv") && e.getMessage().contains("line"), e.getMessage());
        // explicit, right encoding
        f.encoding = "ISO-8859-1";
        Path latin = file("l.csv", "id,name,amt\n1,Café,10\n2,Zürich €,20\n", cp1252);
        Path u = file("u.csv", "id,name,amt\n1,Café,10\n2,Zürich €,20\n", StandardCharsets.UTF_8);
        FeedConfig g = new FeedConfig();
        g.name = "t";
        g.keyColumns = List.of("id");
        g.encoding = "cp1252";
        assertEquals("MATCH", run(g, latin, latin).status());
        assertEquals(Charset.forName("windows-1252"), DatasetReaders.charsetFor(latin, "auto"));
        assertEquals(StandardCharsets.UTF_8, DatasetReaders.charsetFor(u, "auto"));
    }

    @Test
    void bomFilesAreDetected() throws IOException {
        byte[] body = "id,name\n1,Café\n".getBytes(StandardCharsets.UTF_8);
        byte[] bom = new byte[body.length + 3];
        bom[0] = (byte) 0xEF; bom[1] = (byte) 0xBB; bom[2] = (byte) 0xBF;
        System.arraycopy(body, 0, bom, 3, body.length);
        Path a = tmp.resolve("bom.csv");
        Files.write(a, bom);
        Path b = file("utf16.csv", "﻿id,name\n1,Café\n", StandardCharsets.UTF_16LE);
        FeedConfig f = new FeedConfig();
        f.name = "t";
        f.keyColumns = List.of("id");
        DiffResult r = run(f, a, b);
        assertEquals("MATCH", r.status(), r.columnsOnlyInA + " " + r.columnsOnlyInB);
        assertEquals("UTF-16", r.encodingB);
    }

    // ------------------------------------------------------------------ M3 typed columns
    @Test
    void datesInTwoFormatsWithDayTolerance() throws IOException {
        ColumnRule d = ColumnRule.of(ColumnRule.Type.DATE);
        d.dateFormatsB = List.of("dd/MM/yyyy");
        FeedConfig f = feed(d);
        DiffResult r = pairs(f, new String[][]{
                {"2026-11-28", "28/11/2026"},          // k0 match
                {"2026-11-29", "28/11/2026"},          // k1 mismatch (no tolerance)
                {"", ""},                              // k2 match
                {"2026-02-30", "28/02/2026"},          // k3 invalid date on A: parse error
                {"2026-11-28", "2026-11-28"},          // k4 identical text: match (B can't parse it, but same text)
        });
        assertEquals(Set.of("k1", "k3"), mismatched(r));
        assertEquals(1, r.parseErrorsA[0]);
        assertEquals(1, r.parseErrorsB[0]);
        assertEquals("DATE", r.columnTypes.get(0));
        d.tolerance = 1;
        assertEquals(Set.of("k3"), mismatched(pairs(f, new String[][]{
                {"2026-11-29", "28/11/2026"}, {"2026-11-27", "28/11/2026"}, {"2026-11-26", "26/11/2026"}, {"2026-02-30", "01/03/2026"}})));
        // both formats accepted on both sides; month names; ISO date-time keeps the date part by default
        ColumnRule two = ColumnRule.of(ColumnRule.Type.DATE);
        two.dateFormats = List.of("yyyy-MM-dd", "dd/MM/yyyy", "dd-MMM-yyyy");
        assertTrue(eq(two, "28/11/2026", "2026-11-28"));
        assertTrue(eq(two, "28-nov-2026", "2026-11-28"));
        assertTrue(eq(ColumnRule.of(ColumnRule.Type.DATE), "2026-11-28T00:00:00", "20261128"));
        assertTrue(eq(ColumnRule.of(ColumnRule.Type.DATE), "NULL", ""));
        assertFalse(eq(ColumnRule.of(ColumnRule.Type.DATE), "2026-11-28", ""));
    }

    @Test
    void dateTimesWithSecondsTolerance() {
        ColumnRule t = ColumnRule.of(ColumnRule.Type.DATETIME);
        assertTrue(eq(t, "2026-11-28 10:00:00", "2026-11-28T10:00"));
        assertFalse(eq(t, "2026-11-28 10:00:00", "2026-11-28T10:00:05"));
        t.tolerance = 5;
        assertTrue(eq(t, "2026-11-28 10:00:00", "2026-11-28T10:00:05"));
        assertFalse(eq(t, "2026-11-28 10:00:00", "2026-11-28T10:00:05.5"));
        assertTrue(eq(t, "2026-11-28T10:00:00Z", "2026-11-28T11:00:00+01:00"));
        assertTrue(eq(t, "2026-11-28", "2026-11-28 00:00:00"));
        ColumnRule fmt = ColumnRule.of(ColumnRule.Type.DATETIME);
        fmt.dateFormatsA = List.of("dd/MM/yyyy HH:mm:ss");
        fmt.dateFormatsB = List.of("yyyy-MM-dd'T'HH:mm:ss");
        assertTrue(eq(fmt, "28/11/2026 10:00:00", "2026-11-28T10:00:00"));
        assertFalse(eq(fmt, "28/11/2026 10:00:01", "2026-11-28T10:00:00"));
    }

    @Test
    void booleanVariants() throws IOException {
        ColumnRule b = ColumnRule.of(ColumnRule.Type.BOOLEAN);
        assertTrue(eq(b, "Y", "true"));
        assertTrue(eq(b, "1", "yes"));
        assertTrue(eq(b, "N", "FALSE"));
        assertTrue(eq(b, "0", "no"));
        assertTrue(eq(b, "t", "Y"));
        assertFalse(eq(b, "Y", "N"));
        assertFalse(eq(b, "Y", ""));
        ColumnRule custom = ColumnRule.of(ColumnRule.Type.BOOLEAN);
        custom.trueTokens = List.of("ELIGIBLE");
        custom.falseTokens = List.of("INELIGIBLE");
        assertTrue(eq(custom, "eligible", "Eligible"));
        assertFalse(eq(custom, "Y", "ELIGIBLE"));        // Y is not a token any more: parse error
        DiffResult r = pairs(feed(b), new String[][]{{"Y", "true"}, {"maybe", "true"}});
        assertEquals(Set.of("k1"), mismatched(r));
        assertEquals(1, r.parseErrorsA[0]);
    }

    @Test
    void valueMaps() throws IOException {
        ColumnRule rating = ColumnRule.of(ColumnRule.Type.TEXT);
        rating.valueMap = Map.of("AA-", "AA", "A+", "A1");
        assertTrue(eq(rating, "AA-", "AA"));
        assertTrue(eq(rating, " A+ ", "A1"));
        assertFalse(eq(rating, "aa-", "AA"));
        rating.caseInsensitive = true;
        assertTrue(eq(rating, "aa-", "AA"));
        ColumnRule legacy = ColumnRule.of(ColumnRule.Type.TEXT);
        legacy.valueMapA = Map.of("L01", "IRS", "L02", "XCCY");
        assertTrue(eq(legacy, "L01", "IRS"));
        assertFalse(eq(legacy, "IRS", "L01"));          // the B side is not mapped
        // side map first, then common map
        ColumnRule both = ColumnRule.of(ColumnRule.Type.TEXT);
        both.valueMapA = Map.of("OLD", "AA-");
        both.valueMap = Map.of("AA-", "AA");
        assertTrue(eq(both, "OLD", "AA-"));
        // maps on typed columns: applied before parsing
        ColumnRule flag = ColumnRule.of(ColumnRule.Type.BOOLEAN);
        flag.valueMap = Map.of("ELIG", "Y", "NOT ELIG", "N");
        assertTrue(eq(flag, "ELIG", "true"));
        ColumnRule n = num();
        n.valueMapB = Map.of("-", "0");
        assertTrue(eq(n, "0", "-"));
        DiffResult r = pairs(feed(rating), new String[][]{{"AA-", "AA"}, {"BBB", "BB"}});
        assertEquals(Set.of("k1"), mismatched(r));
        assertTrue(r.columnRules.get(0).contains("value map (2)"), r.columnRules.get(0));
    }

    @Test
    void consolidationUsesColumnSemantics() throws IOException {
        Path a = file("a.csv", "id;amt;rating;d\n1;1.000,50;AA-;2026-11-28\n1;2,50;AA;28/11/2026\n2;x;A;2026-01-01\n");
        Path b = file("b.csv", "id;amt;rating;d\n1;1003;AA;2026-11-28\n2;x;A;2026-01-01\n");
        FeedConfig f = new FeedConfig();
        f.name = "t";
        f.delimiter = ";";
        f.decimalSeparator = ",";
        f.keyColumns = List.of("id");
        f.allowDuplicateKeys = true;
        f.columns.put("amt", num());
        ColumnRule rating = ColumnRule.of(ColumnRule.Type.TEXT);
        rating.valueMap = Map.of("AA-", "AA");
        f.columns.put("rating", rating);
        ColumnRule d = ColumnRule.of(ColumnRule.Type.DATE);
        d.dateFormats = List.of("yyyy-MM-dd", "dd/MM/yyyy");
        f.columns.put("d", d);
        DiffResult r = run(f, a, b);
        // key 1: amt 1000.5 + 2.5 = 1003, ratings map to one value, dates are the same day; only row_count differs
        assertEquals(1, r.matchedWithDiffs);
        DiffResult.RowDiff k1 = r.diffRows.get(0);
        assertEquals("1", k1.keyValues()[0]);
        assertArrayEquals(new int[]{r.compareColumns.indexOf(DiffEngine.ROW_COUNT)}, k1.mismatch());
        assertEquals("1003", k1.a()[0]);
        assertEquals("AA", k1.a()[1]);
        assertEquals("2026-11-28", k1.a()[2]);
        // key 2: unparseable amount on both sides, same text: equal, but counted
        assertEquals(1, r.parseErrorsA[0]);
        assertEquals(1, r.parseErrorsB[0]);
        assertNull(r.totalsA[r.compareColumns.indexOf(DiffEngine.ROW_COUNT)]);
        assertEquals(0, new java.math.BigDecimal("1003").compareTo(r.totalsA[0]));
    }

    // ------------------------------------------------------------------ M8 rollups
    @Test
    void rollupNoneHasNoTotals() throws IOException {
        Path a = file("a.csv", "id,rwa,avg_risk_weight_pct,score,fx_rate\n1,100,20,1,1.1\n2,200,50,2,1.2\n");
        Path b = file("b.csv", "id,rwa,avg_risk_weight_pct,score,fx_rate\n1,100,20,1,1.1\n2,250,55,2,1.2\n");
        FeedConfig f = new FeedConfig();
        f.name = "t";
        f.keyColumns = List.of("id");
        f.defaultType = ColumnRule.Type.NUMERIC;
        ColumnRule score = num();
        score.rollup = ColumnRule.Rollup.NONE;
        f.columns.put("score", score);
        ColumnRule sumRate = num();
        sumRate.rollup = ColumnRule.Rollup.SUM;          // explicit SUM beats the name heuristic
        f.columns.put("fx_rate", sumRate);
        DiffRequest req = new DiffRequest();
        req.config = f;
        req.baseline = a; req.baselineName = "a.csv";
        req.testrun = b; req.testrunName = "b.csv";
        req.workDir = tmp.resolve("w");
        req.groupings.put("all", List.of("id"));
        DiffResult r = new DiffEngine().run(req);
        int rwa = r.compareColumns.indexOf("rwa"), pct = r.compareColumns.indexOf("avg_risk_weight_pct"),
                sc = r.compareColumns.indexOf("score"), fx = r.compareColumns.indexOf("fx_rate");
        assertEquals(0, new java.math.BigDecimal("300").compareTo(r.totalsA[rwa]));
        assertEquals(0, new java.math.BigDecimal("350").compareTo(r.totalsB[rwa]));
        assertNull(r.totalsA[pct]);
        assertNull(r.totalsB[pct]);
        assertNull(r.totalsA[sc]);
        assertNotNull(r.totalsA[fx]);
        assertTrue(r.hasTotal(rwa));
        assertFalse(r.hasTotal(pct));
        assertFalse(r.hasTotal(sc));
        assertNull(r.groups.get(0).get("2").totalsA[pct]);
        assertNotNull(r.groups.get(0).get("2").totalsA[rwa]);
        DiffResult x = roundTrip(r);
        assertArrayEquals(r.rollupSum, x.rollupSum);
        assertNull(x.totalsA[pct]);
    }

    // ------------------------------------------------------------------ codec
    private static DiffResult roundTrip(DiffResult r) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        DiffResultCodec.write(r, out);
        return DiffResultCodec.read(new ByteArrayInputStream(out.toByteArray()));
    }

    @Test
    void codecKeepsDataQualityAndReadsVersion1() throws IOException {
        Path a = file("a.csv", "id,v,w\n1,abc,x\n5,7,y\n5,8,y\n6,1\n");
        Path b = file("b.csv", "id,v,w\n1,1,x\n5,7,y\n");
        FeedConfig f = feed(num());
        f.delimiter = ",";
        DiffResult r = run(f, a, b);
        assertEquals("ERRORS", r.dataQuality());
        DiffResult x = roundTrip(r);
        assertEquals(r.dataQualitySummary().toString(), x.dataQualitySummary().toString());
        assertEquals(r.parseErrorSamples, x.parseErrorSamples);
        assertEquals(r.badRows, x.badRows);
        assertArrayEquals(r.duplicates.get(0).lines(), x.duplicates.get(0).lines());
        assertEquals(r.columnTypes, x.columnTypes);
        assertEquals(r.encodingA, x.encodingA);
        assertEquals(r.equalRows.get(0).duplicate(), x.equalRows.get(0).duplicate());
        assertTrue(x.equalRows.stream().anyMatch(DiffResult.RowDiff::duplicate));

        // a result stored by the previous version still loads, with neutral defaults
        ByteArrayOutputStream v1 = new ByteArrayOutputStream();
        DiffResultCodec.write(r, v1, 1);
        DiffResult old = DiffResultCodec.read(new ByteArrayInputStream(v1.toByteArray()));
        assertEquals(r.rowsA, old.rowsA);
        assertEquals(r.diffRows.size(), old.diffRows.size());
        assertEquals(r.duplicates.size(), old.duplicates.size());
        assertEquals(0, old.duplicates.get(0).lines().length);
        assertArrayEquals(old.numeric, old.rollupSum);
        assertEquals(old.compareColumns.size(), old.parseErrorsA.length);
        assertEquals(old.compareColumns.size(), old.columnTypes.size());
        assertTrue(old.badRows.isEmpty());
        assertFalse(old.equalRows.get(0).duplicate());
        assertEquals("WARNINGS", old.dataQuality());    // duplicates are still known from v1 counts
    }

    @Test
    void oldFeedJsonStillLoads() throws Exception {
        String json = "{\"name\":\"t\",\"delimiter\":\"|\",\"encoding\":\"UTF-8\",\"keyColumns\":[\"id\"],"
                + "\"columns\":{\"v\":{\"type\":\"NUMERIC\",\"tolerance\":0.01,\"tolerancePct\":null,\"ignoreDecimals\":false,"
                + "\"round\":2,\"caseInsensitive\":false,\"trim\":true,\"aggregate\":\"AUTO\"}}}";
        tools.jackson.databind.json.JsonMapper m = tools.jackson.databind.json.JsonMapper.builder().build();
        FeedConfig f = m.readValue(json, FeedConfig.class);
        assertEquals("UTF-8", f.encoding);
        assertEquals(".", f.decimalSeparator);
        assertEquals(FeedConfig.DEFAULT_NULL_TOKENS, f.nullTokens);
        ColumnRule v = f.columns.get("v");
        assertNull(v.rollup);
        assertNull(v.valueMap);
        assertTrue(new CellComparer(f, v, "v").equal("1.004", "1.00"));
        // and the new fields round-trip
        v.rollup = ColumnRule.Rollup.NONE;
        v.valueMap = Map.of("-", "0");
        f.decimalSeparator = ",";
        FeedConfig g = m.readValue(m.writeValueAsString(f), FeedConfig.class);
        assertEquals(ColumnRule.Rollup.NONE, g.columns.get("v").rollup);
        assertEquals(Map.of("-", "0"), g.columns.get("v").valueMap);
        assertEquals(",", g.decimalSeparator);
        assertFalse(m.writeValueAsString(f).contains("typedColumn"));
    }
}
