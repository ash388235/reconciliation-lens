package com.recon.engine;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Consumer;
import java.util.stream.Stream;

/**
 * Key-based diff of a baseline (A) and a test run (B).
 *
 * Pipeline (built so it can scale out later):
 *  1. stream both inputs once and hash-partition rows by primary key into P binary files per side;
 *  2. diff each partition independently (A partition in a HashMap, B partition streamed against it), in parallel;
 *  3. merge the partial results (counts, column stats, group stats, capped detail rows).
 * Only one partition per thread is in memory at a time, so feed size is bounded by disk, not heap.
 * The same partition-by-key step is what a multi-node version would distribute across workers.
 */
public class DiffEngine {

    public DiffResult run(DiffRequest req) throws IOException {
        return run(req, msg -> {});
    }

    public DiffResult run(DiffRequest req, Consumer<String> progress) throws IOException {
        long t0 = System.currentTimeMillis();
        FeedConfig cfg = req.config;
        EngineSettings st = req.settings == null ? new EngineSettings() : req.settings;
        if (cfg.keyColumns == null || cfg.keyColumns.isEmpty())
            throw new IllegalArgumentException("Feed '" + cfg.name + "' has no primary key column");

        DiffResult res = new DiffResult();
        res.feedName = cfg.name;
        res.baselineFile = req.baselineName;
        res.testrunFile = req.testrunName;
        res.keyColumns = new ArrayList<>(cfg.keyColumns);
        if (req.groupings != null) req.groupings.forEach((k, v) -> {
            res.groupingNames.add(k);
            res.groupingColumns.add(new ArrayList<>(v));
            res.groups.add(new HashMap<>());
        });

        Files.createDirectories(req.workDir);
        Path partDir = Files.createTempDirectory(req.workDir, "parts-");
        try {
            Layout lay;
            int partitions;
            try (RowReader ra = DatasetReaders.open(req.baseline, req.baselineName, cfg);
                 RowReader rb = DatasetReaders.open(req.testrun, req.testrunName, cfg)) {
                lay = layout(cfg, res, ra.headers(), rb.headers());
                long bytes = Files.size(req.baseline) + Files.size(req.testrun);
                partitions = (int) Math.max(1, Math.min(4096, (bytes + st.partitionTargetBytes - 1) / st.partitionTargetBytes));
                RowFilter fA = null, fB = null;
                if (req.filters != null) {
                    if (req.filters.stream().allMatch(f -> f.values == null || f.values.isEmpty())) {
                        progress.accept("Nothing requested yet: headers only");
                        res.partitions = 0;
                        res.threads = 0;
                        res.elapsedMs = System.currentTimeMillis() - t0;
                        return res;
                    }
                    boolean keysOnly = req.filters.stream().allMatch(f -> f.columns.equals(cfg.keyColumns));
                    if (keysOnly) {
                        fA = new RowFilter(req.filters, ra.headers(), "baseline", null);
                        fB = new RowFilter(req.filters, rb.headers(), "test run", null);
                    } else {
                        // pass 1: keys of rows matching on either side, so a row that moved (e.g. to another
                        // portfolio) is still compared with its counterpart
                        progress.accept("Filtered diff: finding matching keys");
                        Set<String> keys = new HashSet<>();
                        collectKeys(req.baseline, req.baselineName, cfg, new RowFilter(req.filters, ra.headers(), "baseline", null), lay.keyA, keys);
                        collectKeys(req.testrun, req.testrunName, cfg, new RowFilter(req.filters, rb.headers(), "test run", null), lay.keyB, keys);
                        fA = new RowFilter(null, null, null, keys);
                        fB = fA;
                        progress.accept("Filtered diff: " + keys.size() + " key(s) match");
                    }
                }
                progress.accept("Partitioning baseline into " + partitions + " partition(s)");
                res.rowsA = partition(ra, partDir, "a", partitions, lay.keyA, fA);
                progress.accept("Partitioning test run (" + res.rowsA + " baseline rows read)");
                res.rowsB = partition(rb, partDir, "b", partitions, lay.keyB, fB);
            }
            res.partitions = partitions;
            res.threads = Math.min(partitions, st.effectiveThreads());
            progress.accept("Diffing " + res.rowsA + " vs " + res.rowsB + " rows in " + partitions
                    + " partition(s) on " + res.threads + " thread(s)");

            Merger merger = new Merger(res, lay.n, st);
            ExecutorService pool = Executors.newFixedThreadPool(res.threads);
            try {
                List<Future<?>> fs = new ArrayList<>();
                final int total = partitions;
                final int[] done = {0};
                for (int p = 0; p < partitions; p++) {
                    final int part = p;
                    fs.add(pool.submit(() -> {
                        Partial partial = diffPartition(partDir, part, lay, st);
                        if (req.partitionSink != null) {
                            req.partitionSink.accept("a", part, partDir.resolve("a-" + part + ".bin"));
                            req.partitionSink.accept("b", part, partDir.resolve("b-" + part + ".bin"));
                        }
                        merger.merge(partial);
                        try { Files.deleteIfExists(partDir.resolve("a-" + part + ".bin")); Files.deleteIfExists(partDir.resolve("b-" + part + ".bin")); }
                        catch (IOException ignored) { }
                        synchronized (done) {
                            done[0]++;
                            if (total > 1) progress.accept("Diffed partition " + done[0] + "/" + total);
                        }
                        return null;
                    }));
                }
                for (Future<?> f : fs) f.get();
            } catch (ExecutionException e) {
                Throwable c = e.getCause();
                if (c instanceof UncheckedIOException u) throw u.getCause();
                if (c instanceof RuntimeException r) throw r;
                throw new IOException(c);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("Interrupted", e);
            } finally {
                pool.shutdownNow();
            }
            res.matchedEqual = res.matchedKeys - res.matchedWithDiffs;
            res.elapsedMs = System.currentTimeMillis() - t0;
            return res;
        } finally {
            deleteTree(partDir);
        }
    }

    // ------------------------------------------------------------------ column layout
    static final class Layout {
        int n;
        int[] keyA, keyB, idxA, idxB;
        int[][] groupA, groupB;
        CellComparer[] cmp;
        boolean[] numeric;
        Consolidator consA, consB;   // non-null when duplicate keys are consolidated
    }

    public static final String ROW_COUNT = "row_count";

    private Layout layout(FeedConfig cfg, DiffResult res, List<String> hA, List<String> hB) {
        res.headersA = new ArrayList<>(hA);
        res.headersB = new ArrayList<>(hB);
        Layout l = new Layout();
        l.keyA = indexes(cfg.keyColumns, hA, "baseline", "key");
        l.keyB = indexes(cfg.keyColumns, hB, "test run", "key");
        int ng = res.groupingColumns.size();
        l.groupA = new int[ng][];
        l.groupB = new int[ng][];
        for (int g = 0; g < ng; g++) {
            l.groupA[g] = indexes(res.groupingColumns.get(g), hA, "baseline", "link");
            l.groupB[g] = indexes(res.groupingColumns.get(g), hB, "test run", "link");
        }
        Set<String> keys = new HashSet<>(cfg.keyColumns);
        List<CellComparer> cmps = new ArrayList<>();
        List<Integer> ia = new ArrayList<>(), ib = new ArrayList<>();
        for (int i = 0; i < hA.size(); i++) {
            String c = hA.get(i);
            if (keys.contains(c)) continue;
            ColumnRule r = cfg.ruleFor(c);
            if (r.type == ColumnRule.Type.IGNORE) { res.columnsIgnored.add(c); continue; }
            int j = hB.indexOf(c);
            if (j < 0) { res.columnsOnlyInA.add(c); continue; }
            res.compareColumns.add(c);
            res.columnRules.add(r.describe());
            cmps.add(new CellComparer(r));
            ia.add(i);
            ib.add(j);
        }
        for (String c : hB) {
            if (keys.contains(c) || hA.contains(c)) continue;
            if (cfg.ruleFor(c).type == ColumnRule.Type.IGNORE) res.columnsIgnored.add(c);
            else res.columnsOnlyInB.add(c);
        }
        if (cfg.allowDuplicateKeys) {
            res.allowDuplicateKeys = true;
            for (int i = 0; i < res.compareColumns.size(); i++)
                res.columnRules.set(i, res.columnRules.get(i) + " [" + cfg.ruleFor(res.compareColumns.get(i)).effectiveAggregate().name().toLowerCase() + "]");
            res.compareColumns.add(ROW_COUNT);
            res.columnRules.add("rows per key, exact");
            cmps.add(new CellComparer(ColumnRule.of(ColumnRule.Type.NUMERIC)));
            ia.add(hA.size());
            ib.add(hB.size());
            res.headersA.add(ROW_COUNT);
            res.headersB.add(ROW_COUNT);
            l.consA = new Consolidator(hA, cfg);
            l.consB = new Consolidator(hB, cfg);
        }
        l.n = cmps.size();
        l.cmp = cmps.toArray(new CellComparer[0]);
        l.idxA = ia.stream().mapToInt(Integer::intValue).toArray();
        l.idxB = ib.stream().mapToInt(Integer::intValue).toArray();
        l.numeric = new boolean[l.n];
        for (int i = 0; i < l.n; i++) l.numeric[i] = l.cmp[i].isNumeric();
        res.numeric = l.numeric;
        res.mismatchesPerColumn = new long[l.n];
        res.totalsA = new BigDecimal[l.n];
        res.totalsB = new BigDecimal[l.n];
        return l;
    }

    private static int[] indexes(List<String> cols, List<String> headers, String side, String what) {
        int[] out = new int[cols.size()];
        for (int i = 0; i < out.length; i++) {
            out[i] = headers.indexOf(cols.get(i));
            if (out[i] < 0)
                throw new IllegalArgumentException("The " + what + " column '" + cols.get(i) + "' is not in the "
                        + side + " file. Columns found: " + headers);
        }
        return out;
    }

    static String join(String[] row, int[] idx) {
        if (idx.length == 1) return row[idx[0]].trim();
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < idx.length; i++) {
            if (i > 0) sb.append(DiffResult.SEP);
            sb.append(row[idx[i]].trim());
        }
        return sb.toString();
    }

    static String[] pick(String[] row, int[] idx) {
        String[] out = new String[idx.length];
        for (int i = 0; i < idx.length; i++) out[i] = row[idx[i]].trim();
        return out;
    }

    // ------------------------------------------------------------------ step 1: partition
    /** Partition a raw key (values trimmed and joined by DiffResult.SEP) lands in. Stable across JVMs. */
    public static int partitionOf(String rawKey, int partitions) {
        return partitions <= 1 ? 0 : Math.floorMod(rawKey.hashCode(), partitions);
    }

    /** Raw key of a row (key columns trimmed, joined by DiffResult.SEP). */
    public static String rawKey(String[] row, List<String> headers, List<String> keyColumns) {
        int[] idx = new int[keyColumns.size()];
        for (int i = 0; i < idx.length; i++) {
            idx[i] = headers.indexOf(keyColumns.get(i));
            if (idx[i] < 0) throw new IllegalArgumentException("Key column " + keyColumns.get(i) + " not in " + headers);
        }
        return join(row, idx);
    }

    /** Row predicate: any filter's column values in its value set, or (keys != null) the row's key in keys. */
    static final class RowFilter {
        final int[][] idx;
        final List<Set<String>> values = new ArrayList<>();
        final Set<String> keys;

        RowFilter(List<DiffRequest.KeyFilter> filters, List<String> headers, String side, Set<String> keys) {
            this.keys = keys;
            if (filters == null) { idx = new int[0][]; return; }
            idx = new int[filters.size()][];
            for (int i = 0; i < idx.length; i++) {
                idx[i] = indexes(filters.get(i).columns, headers, side, "filter");
                values.add(filters.get(i).values == null ? Set.of() : filters.get(i).values);
            }
        }

        boolean test(String[] row, String key) {
            if (keys != null) return keys.contains(key);
            for (int i = 0; i < idx.length; i++) if (values.get(i).contains(join(row, idx[i]))) return true;
            return false;
        }
    }

    private static void collectKeys(Path file, String name, FeedConfig cfg, RowFilter f, int[] keyIdx, Set<String> keys) throws IOException {
        try (RowReader r = DatasetReaders.open(file, name, cfg)) {
            String[] row;
            while ((row = r.next()) != null) {
                String k = join(row, keyIdx);
                if (f.test(row, k)) keys.add(k);
            }
        }
    }

    private long partition(RowReader r, Path dir, String prefix, int partitions, int[] keyIdx, RowFilter filter) throws IOException {
        long n = 0;
        try (PartitionFiles.Writer w = new PartitionFiles.Writer(dir, prefix, partitions)) {
            String[] row;
            while ((row = r.next()) != null) {
                String k = join(row, keyIdx);
                if (filter != null && !filter.test(row, k)) continue;
                w.write(partitionOf(k, partitions), row);
                n++;
            }
        }
        return n;
    }

    // ------------------------------------------------------------------ step 2: diff one partition
    static final class Partial {
        long dupA, dupB, matched, withDiffs, onlyA, onlyB, cellDiffs;
        long[] mism;
        BigDecimal[] totA, totB;
        List<DiffResult.RowDiff> diffRows = new ArrayList<>(), equalRows = new ArrayList<>();
        List<DiffResult.SideRow> onlyARows = new ArrayList<>(), onlyBRows = new ArrayList<>();
        Map<String, Integer> dupKeysA = new HashMap<>(), dupKeysB = new HashMap<>();
        List<Map<String, DiffResult.GroupStats>> groups = new ArrayList<>();
        int n;

        Partial(int n, int ng) {
            this.n = n;
            for (int g = 0; g < ng; g++) groups.add(new HashMap<>());
            mism = new long[n];
            totA = new BigDecimal[n];
            totB = new BigDecimal[n];
        }

        DiffResult.GroupStats group(int gi, String g) {
            return groups.get(gi).computeIfAbsent(g, k -> new DiffResult.GroupStats(n));
        }
    }

    static String[] groupValues(String[] row, int[][] groupIdx) {
        String[] out = new String[groupIdx.length];
        for (int g = 0; g < groupIdx.length; g++) out[g] = join(row, groupIdx[g]);
        return out;
    }

    /** One side of a partition: one row per key (first row, or the consolidated row when duplicates are allowed). */
    private LinkedHashMap<String, String[]> load(Path file, int[] keyIdx, int[] valIdx, int[][] groupIdx, boolean[] numeric,
                                                 Consolidator cons, BigDecimal[] totals, Map<String, Integer> dupKeys,
                                                 long[] dupCount, Partial out, boolean sideA) throws IOException {
        LinkedHashMap<String, String[]> map = new LinkedHashMap<>();
        Map<String, List<String[]>> multi = cons == null ? null : new HashMap<>();
        try (PartitionFiles.Reader r = new PartitionFiles.Reader(file)) {
            String[] row;
            while ((row = r.next()) != null) {
                String k = join(row, keyIdx);
                String[] prev = map.putIfAbsent(k, row);
                if (prev != null) {
                    dupCount[0]++;
                    dupKeys.merge(k, 2, (a, b) -> a + 1);
                    if (cons == null) continue;          // unique-key mode: first row wins
                    multi.computeIfAbsent(k, x -> { List<String[]> l = new ArrayList<>(); l.add(prev); return l; }).add(row);
                }
                sum(totals, row, valIdx, numeric);        // totals over every raw row
                for (int g = 0; g < groupIdx.length; g++) {
                    DiffResult.GroupStats gs = out.group(g, join(row, groupIdx[g]));
                    sum(sideA ? gs.totalsA : gs.totalsB, row, valIdx, numeric);
                }
            }
        }
        if (cons != null) {
            for (var e : map.entrySet()) {
                List<String[]> rows = multi.get(e.getKey());
                e.setValue(cons.consolidate(rows == null ? List.<String[]>of(e.getValue()) : rows));
            }
        }
        for (String[] row : map.values()) {
            for (int g = 0; g < groupIdx.length; g++) {
                DiffResult.GroupStats gs = out.group(g, join(row, groupIdx[g]));
                if (sideA) gs.rowsA++;
                else gs.rowsB++;
            }
        }
        return map;
    }

    private Partial diffPartition(Path dir, int p, Layout l, EngineSettings st) {
        int ng = l.groupA.length;
        Partial out = new Partial(l.n, ng);
        // row_count is synthetic: do not sum it into totals from raw rows
        boolean[] sumMask = l.numeric.clone();
        if (l.consA != null) sumMask[l.n - 1] = false;
        try {
            long[] dA = new long[1], dB = new long[1];
            Map<String, String[]> mapA = load(dir.resolve("a-" + p + ".bin"), l.keyA, l.idxA, l.groupA, sumMask, l.consA,
                    out.totA, out.dupKeysA, dA, out, true);
            Map<String, String[]> mapB = load(dir.resolve("b-" + p + ".bin"), l.keyB, l.idxB, l.groupB, sumMask, l.consB,
                    out.totB, out.dupKeysB, dB, out, false);
            out.dupA = dA[0];
            out.dupB = dB[0];
            int[] scratch = new int[l.n];
            for (var e : mapB.entrySet()) {
                String k = e.getKey();
                String[] row = e.getValue();
                String[] gB = groupValues(row, l.groupB);
                String[] a = mapA.remove(k);
                if (a == null) {
                    out.onlyB++;
                    for (int g = 0; g < ng; g++) out.group(g, gB[g]).onlyB++;
                    if (out.onlyBRows.size() < st.maxDetailRows)
                        out.onlyBRows.add(new DiffResult.SideRow(pick(row, l.keyB), gB, row));
                    continue;
                }
                out.matched++;
                int nm = 0;
                for (int i = 0; i < l.n; i++) {
                    if (!l.cmp[i].equal(a[l.idxA[i]], row[l.idxB[i]])) {
                        scratch[nm++] = i;
                        out.mism[i]++;
                    }
                }
                String[] gA = groupValues(a, l.groupA);
                for (int g = 0; g < ng; g++) {
                    DiffResult.GroupStats gs = out.group(g, gA[g]);
                    gs.matched++;
                    if (nm > 0) gs.withDiffs++;
                    if (!gA[g].equals(gB[g])) {           // record moved to another group: count it under both
                        DiffResult.GroupStats g2 = out.group(g, gB[g]);
                        g2.matched++;
                        if (nm > 0) g2.withDiffs++;
                    }
                }
                if (nm > 0) {
                    out.withDiffs++;
                    out.cellDiffs += nm;
                    if (out.diffRows.size() < st.maxDetailRows)
                        out.diffRows.add(new DiffResult.RowDiff(pick(a, l.keyA), gA, gB, pick(a, l.idxA), pick(row, l.idxB),
                                Arrays.copyOf(scratch, nm)));
                } else if (out.equalRows.size() < st.maxEqualRows) {
                    out.equalRows.add(new DiffResult.RowDiff(pick(a, l.keyA), gA, gB, pick(a, l.idxA), pick(row, l.idxB), new int[0]));
                }
            }
            for (String[] a : mapA.values()) {
                out.onlyA++;
                String[] gA = groupValues(a, l.groupA);
                for (int g = 0; g < ng; g++) out.group(g, gA[g]).onlyA++;
                if (out.onlyARows.size() < st.maxDetailRows)
                    out.onlyARows.add(new DiffResult.SideRow(pick(a, l.keyA), gA, a));
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return out;
    }

    private static void sum(BigDecimal[] tot, String[] row, int[] idx, boolean[] numeric) {
        for (int i = 0; i < idx.length; i++) {
            if (!numeric[i]) continue;
            BigDecimal v = CellComparer.parse(row[idx[i]]);
            if (v != null) tot[i] = tot[i] == null ? v : tot[i].add(v);
        }
    }

    static void addAll(BigDecimal[] into, BigDecimal[] from) {
        for (int i = 0; i < into.length; i++)
            if (from[i] != null) into[i] = into[i] == null ? from[i] : into[i].add(from[i]);
    }

    // ------------------------------------------------------------------ step 3: merge
    static final class Merger {
        private final DiffResult r;
        private final EngineSettings st;
        private static final int MAX_DUP_KEYS = 10_000;

        Merger(DiffResult r, int n, EngineSettings st) {
            this.r = r;
            this.st = st;
        }

        synchronized void merge(Partial p) {
            r.duplicateKeysA += p.dupA;
            r.duplicateKeysB += p.dupB;
            r.matchedKeys += p.matched;
            r.matchedWithDiffs += p.withDiffs;
            r.onlyInA += p.onlyA;
            r.onlyInB += p.onlyB;
            r.cellDiffs += p.cellDiffs;
            for (int i = 0; i < p.mism.length; i++) r.mismatchesPerColumn[i] += p.mism[i];
            addAll(r.totalsA, p.totA);
            addAll(r.totalsB, p.totB);
            r.diffRowsTruncated |= addCapped(r.diffRows, p.diffRows, st.maxDetailRows) || p.diffRows.size() < p.withDiffs;
            r.equalRowsTruncated |= addCapped(r.equalRows, p.equalRows, st.maxEqualRows) || p.equalRows.size() < p.matched - p.withDiffs;
            r.onlyATruncated |= addCapped(r.onlyARows, p.onlyARows, st.maxDetailRows) || p.onlyARows.size() < p.onlyA;
            r.onlyBTruncated |= addCapped(r.onlyBRows, p.onlyBRows, st.maxDetailRows) || p.onlyBRows.size() < p.onlyB;
            for (var e : p.dupKeysA.entrySet()) addDup("baseline", e.getKey(), e.getValue());
            for (var e : p.dupKeysB.entrySet()) addDup("testrun", e.getKey(), e.getValue());
            for (int gi = 0; gi < p.groups.size(); gi++) {
                Map<String, DiffResult.GroupStats> into = r.groups.get(gi);
                for (var e : p.groups.get(gi).entrySet()) {
                    DiffResult.GroupStats g = into.get(e.getKey());
                    if (g == null) into.put(e.getKey(), e.getValue());
                    else g.merge(e.getValue());
                }
            }
        }

        private void addDup(String side, String key, int count) {
            if (r.duplicates.size() < MAX_DUP_KEYS) r.duplicates.add(new DiffResult.DuplicateKey(side, key.replace(DiffResult.SEP, '|'), count));
            else r.duplicatesTruncated = true;
        }

        private static <T> boolean addCapped(List<T> into, List<T> from, int cap) {
            int room = cap - into.size();
            if (room >= from.size()) { into.addAll(from); return false; }
            if (room > 0) into.addAll(from.subList(0, room));
            return true;
        }
    }

    private static void deleteTree(Path dir) {
        try (Stream<Path> s = Files.walk(dir)) {
            s.sorted(Comparator.reverseOrder()).forEach(f -> { try { Files.deleteIfExists(f); } catch (IOException ignored) { } });
        } catch (IOException ignored) { }
    }
}
