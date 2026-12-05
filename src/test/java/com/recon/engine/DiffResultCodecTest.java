package com.recon.engine;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.Writer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

class DiffResultCodecTest {
    @TempDir Path tmp;

    private DiffResult run(Path a, Path b, FeedConfig cfg, Map<String, List<String>> groups, List<DiffRequest.KeyFilter> filters) throws IOException {
        DiffRequest r = new DiffRequest();
        r.config = cfg;
        r.baseline = a; r.baselineName = a.getFileName().toString();
        r.testrun = b; r.testrunName = b.getFileName().toString();
        r.groupings = new LinkedHashMap<>(groups);
        r.workDir = tmp.resolve("work");
        r.settings.partitionTargetBytes = 64 * 1024;     // several partitions
        r.filters = filters;
        return new DiffEngine().run(r);
    }

    private static FeedConfig tradeCfg() {
        FeedConfig c = new FeedConfig();
        c.name = "t";
        c.keyColumns = List.of("id");
        c.columns.put("amt", ColumnRule.of(ColumnRule.Type.NUMERIC));
        c.ignoreColumns = new ArrayList<>(List.of("ts"));
        return c;
    }

    /** id,pf,amt,ts with planted differences: amt changes, moves between portfolios, adds and drops. */
    private Path[] trades(int n) throws IOException {
        Path a = tmp.resolve("a.csv"), b = tmp.resolve("b.csv");
        try (Writer wa = Files.newBufferedWriter(a); Writer wb = Files.newBufferedWriter(b)) {
            wa.write("id,pf,amt,ts\n");
            wb.write("id,pf,amt,ts\n");
            for (int i = 0; i < n; i++) {
                String pf = "P" + (i % 10);
                if (i % 97 != 0) wa.write("T" + i + "," + pf + "," + (i * 10) + ",2026-01-01\n");          // some only in B
                if (i % 89 == 0) continue;                                                              // some only in A
                String pfB = i % 101 == 0 ? "P" + ((i + 1) % 10) : pf;                                 // moved
                long amt = i % 7 == 0 ? i * 10 + 5 : i * 10;                                           // changed
                wb.write("T" + i + "," + pfB + "," + amt + ",2026-02-02\n");
            }
        }
        return new Path[]{a, b};
    }

    @Test
    void roundTripKeepsEverything() throws IOException {
        Path[] f = trades(20_000);
        DiffResult r = run(f[0], f[1], tradeCfg(), Map.of("pf", List.of("pf")), null);
        assertTrue(r.partitions > 1);
        assertTrue(r.matchedWithDiffs > 0 && r.onlyInA > 0 && r.onlyInB > 0);

        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        DiffResultCodec.write(r, bo);
        DiffResult x = DiffResultCodec.read(new ByteArrayInputStream(bo.toByteArray()));

        assertEquals(r.status(), x.status());
        assertEquals(r.rowsA, x.rowsA);
        assertEquals(r.rowsB, x.rowsB);
        assertEquals(r.matchedWithDiffs, x.matchedWithDiffs);
        assertEquals(r.onlyInA, x.onlyInA);
        assertEquals(r.onlyInB, x.onlyInB);
        assertEquals(r.cellDiffs, x.cellDiffs);
        assertEquals(r.compareColumns, x.compareColumns);
        assertEquals(r.columnsIgnored, x.columnsIgnored);
        assertArrayEquals(r.numeric, x.numeric);
        assertArrayEquals(r.mismatchesPerColumn, x.mismatchesPerColumn);
        assertArrayEquals(r.totalsA, x.totalsA);
        assertArrayEquals(r.totalsB, x.totalsB);
        assertEquals(r.diffRows.size(), x.diffRows.size());
        for (int i = 0; i < r.diffRows.size(); i++) {
            DiffResult.RowDiff p = r.diffRows.get(i), q = x.diffRows.get(i);
            assertArrayEquals(p.keyValues(), q.keyValues());
            assertArrayEquals(p.groupsA(), q.groupsA());
            assertArrayEquals(p.groupsB(), q.groupsB());
            assertArrayEquals(p.a(), q.a());
            assertArrayEquals(p.b(), q.b());
            assertArrayEquals(p.mismatch(), q.mismatch());
        }
        assertEquals(r.equalRows.size(), x.equalRows.size());
        assertArrayEquals(r.onlyARows.get(0).row(), x.onlyARows.get(0).row());
        assertArrayEquals(r.onlyBRows.get(0).groups(), x.onlyBRows.get(0).groups());
        assertEquals(r.groups.get(0).keySet(), x.groups.get(0).keySet());
        DiffResult.GroupStats g1 = r.groups.get(0).get("P3"), g2 = x.groups.get(0).get("P3");
        assertEquals(g1.withDiffs, g2.withDiffs);
        assertEquals(g1.rowsA, g2.rowsA);
        assertArrayEquals(g1.totalsB, g2.totalsB);
        assertEquals(r.partitions, x.partitions);
    }

    @Test
    void largeResultIsCompactAndFast() throws IOException {
        // 300k detail rows of 12 columns
        DiffResult r = new DiffResult();
        r.feedName = "big";
        r.keyColumns = List.of("id");
        r.compareColumns = new ArrayList<>();
        for (int c = 0; c < 12; c++) { r.compareColumns.add("c" + c); r.columnRules.add("text"); }
        r.numeric = new boolean[12];
        r.mismatchesPerColumn = new long[12];
        r.totalsA = new java.math.BigDecimal[12];
        r.totalsB = new java.math.BigDecimal[12];
        for (int i = 0; i < 300_000; i++) {
            String[] a = new String[12], b = new String[12];
            for (int c = 0; c < 12; c++) { a[c] = "v" + (i * 31 + c); b[c] = c == 3 ? "w" + i : a[c]; }
            r.diffRows.add(new DiffResult.RowDiff(new String[]{"K" + i}, new String[0], new String[0], a, b, new int[]{3}));
        }
        long t0 = System.nanoTime();
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        DiffResultCodec.write(r, bo);
        long t1 = System.nanoTime();
        DiffResult x = DiffResultCodec.read(new ByteArrayInputStream(bo.toByteArray()));
        long t2 = System.nanoTime();
        System.out.printf("codec: 300k rows -> %.1f MB, write %d ms, read %d ms%n", bo.size() / 1e6, (t1 - t0) / 1_000_000, (t2 - t1) / 1_000_000);
        assertEquals(300_000, x.diffRows.size());
        assertEquals("w299999", x.diffRows.get(299_999).b()[3]);
        assertTrue(bo.size() < 60_000_000);
    }

    @Test
    void filteredDiffOnKeyColumnsMatchesFullDiffForThoseKeys() throws IOException {
        Path[] f = trades(5_000);
        DiffResult full = run(f[0], f[1], tradeCfg(), Map.of(), null);
        Set<String> keys = new LinkedHashSet<>(List.of("T7", "T14", "T89", "T97", "T100", "T999999"));
        DiffResult part = run(f[0], f[1], tradeCfg(), Map.of(), List.of(new DiffRequest.KeyFilter(List.of("id"), keys)));
        assertEquals(2, part.matchedWithDiffs);   // T7, T14 changed amt
        assertEquals(1, part.onlyInA);            // T89 dropped in B
        assertEquals(1, part.onlyInB);            // T97 new in B
        assertEquals(1, part.matchedEqual);       // T100
        assertEquals(4, part.rowsA);
        assertEquals(full.compareColumns, part.compareColumns);
    }

    @Test
    void filteredDiffOnLinkColumnKeepsRowsThatMovedGroup() throws IOException {
        Path[] f = trades(5_000);
        DiffResult full = run(f[0], f[1], tradeCfg(), Map.of("pf", List.of("pf")), null);
        DiffResult part = run(f[0], f[1], tradeCfg(), Map.of("pf", List.of("pf")),
                List.of(new DiffRequest.KeyFilter(List.of("pf"), Set.of("P3"))));
        DiffResult.GroupStats g = full.groups.get(0).get("P3"), h = part.groups.get(0).get("P3");
        assertEquals(g.rowsA, h.rowsA);
        assertEquals(g.rowsB, h.rowsB);
        assertEquals(g.matched, h.matched);
        assertEquals(g.withDiffs, h.withDiffs);
        assertEquals(g.onlyA, h.onlyA);
        assertEquals(g.onlyB, h.onlyB);
        assertArrayEquals(g.totalsA, h.totalsA);
        assertArrayEquals(g.totalsB, h.totalsB);
        // T303 moved P3 -> P4 (303 % 101 == 0): compared, not reported as dropped
        assertTrue(part.diffRows.stream().anyMatch(d -> d.keyValues()[0].equals("T303") && d.groupsB()[0].equals("P4"))
                || part.equalRows.stream().anyMatch(d -> d.keyValues()[0].equals("T303") && d.groupsB()[0].equals("P4")));
        assertTrue(part.onlyARows.stream().noneMatch(s -> s.keyValues()[0].equals("T303")));
    }

    @Test
    void emptyFilterGivesLayoutOnly() throws IOException {
        Path[] f = trades(1_000);
        DiffResult r = run(f[0], f[1], tradeCfg(), Map.of("pf", List.of("pf")), new ArrayList<>());
        assertEquals(0, r.rowsA);
        assertEquals(0, r.rowsB);
        assertEquals(List.of("pf", "amt"), r.compareColumns);
        assertEquals(List.of("id", "pf", "amt", "ts"), r.headersA);
        assertEquals("MATCH", r.status());
    }
}
