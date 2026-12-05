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
                res.encodingA = ra.charset();
                res.encodingB = rb.charset();
                progress.accept("Partitioning baseline and test run into " + partitions + " partition(s)");
                // both sides are read at the same time: reading/parsing is single-threaded per file and was the
                // longest phase for wide feeds
                final RowFilter ffA = fA;
                java.util.concurrent.CompletableFuture<Long> sideA = java.util.concurrent.CompletableFuture.supplyAsync(() -> {
                    try {
                        return partition(ra, partDir, "a", partitions, lay.keyA, ffA, res, true);
                    } catch (IOException e) {
                        throw new UncheckedIOException(e);
                    }
                });
                try {
                    res.rowsB = partition(rb, partDir, "b", partitions, lay.keyB, fB, res, false);
                } finally {
                    try {
                        res.rowsA = sideA.join();
                    } catch (java.util.concurrent.CompletionException ce) {
                        if (ce.getCause() instanceof UncheckedIOException u) throw u.getCause();
                        if (ce.getCause() instanceof RuntimeException re) throw re;
                        throw ce;
                    }
                    res.badRows.sort(Comparator.comparing(DiffResult.BadRow::side).thenComparingLong(DiffResult.BadRow::line));
                }
            }
            res.partitions = partitions;
            res.threads = Math.min(partitions, st.effectiveThreads());
            applyDetailBudget(lay, st, res, Files.size(req.baseline) + Files.size(req.testrun));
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
                        try {
                            for (String f : new String[]{"a-" + part + ".bin", "b-" + part + ".bin", "a-" + part + ".lines", "b-" + part + ".lines"})
                                Files.deleteIfExists(partDir.resolve(f));
                        } catch (IOException ignored) { }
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

    /**
     * Sizes the kept-detail caps to the heap. A kept row holds both sides' compare values as Strings, so its cost
     * grows with the number of columns: ~1000-column trades cost ~100 KB per kept row, 100x an 18-column feed.
     */
    static void applyDetailBudget(Layout l, EngineSettings st, DiffResult res, long inputBytes) {
        long rows = Math.max(1, res.rowsA + res.rowsB);
        long avgLine = Math.max(16, inputBytes / rows);
        int cells = l.n + l.keyA.length + 2 * l.groupA.length;
        long perRow = 2L * (avgLine + 48L * cells) + 160;   // both sides: chars + String/array overhead
        res.detailRowBytes = perRow;
        long budget = st.detailBudgetBytes();
        if (budget == Long.MAX_VALUE) return;
        long detailRows = Math.max(1_000, budget * 4 / 5 / perRow);   // differences, added and removed rows share 80%
        long equalRows = Math.max(100, budget / 5 / perRow);         // fully matching rows get 20%
        int parts = Math.max(1, res.partitions);
        l.detailQuota = Math.max(1, (detailRows + parts - 1) / parts);
        l.equalQuota = Math.max(1, (equalRows + parts - 1) / parts);
        res.detailRowBudget = detailRows;
        res.equalRowBudget = equalRows;
    }

    // ------------------------------------------------------------------ column layout
    static final class Layout {
        int n;
        int[] keyA, keyB, idxA, idxB;
        int[][] groupA, groupB;
        CellComparer[] cmp;
        boolean[] numeric;
        Consolidator consA, consB;   // non-null when duplicate keys are consolidated
        String[] names;
        ColumnSpec[] specA, specB;   // raw reading of each compare column (null for row_count)
        boolean[] scan;              // typed column: parse every raw row (parse errors, totals)
        boolean[] sumMask;           // totals computed
        boolean[] display;           // detail values shown in canonical form (non-default number format / value map)
        boolean anyDisplay;
        // memory budget for kept detail rows, split evenly over the partitions so the kept set is the same on every
        // run of the same inputs (a shared first-come budget depended on thread timing)
        long detailQuota = Long.MAX_VALUE, equalQuota = Long.MAX_VALUE;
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
        List<ColumnRule> rules = new ArrayList<>();
        List<Integer> ia = new ArrayList<>(), ib = new ArrayList<>();
        boolean cons = cfg.allowDuplicateKeys;
        for (int i = 0; i < hA.size(); i++) {
            String c = hA.get(i);
            if (keys.contains(c)) continue;
            ColumnRule r = cfg.ruleFor(c);
            if (r.type == ColumnRule.Type.IGNORE) { res.columnsIgnored.add(c); continue; }
            int j = hB.indexOf(c);
            if (j < 0) { res.columnsOnlyInA.add(c); continue; }
            CellComparer raw = new CellComparer(cfg, r, c);   // validates the column's settings
            res.compareColumns.add(c);
            res.columnRules.add(raw.describe());
            res.columnTypes.add(raw.type().name());
            cmps.add(cons ? CellComparer.canonical(cfg, r) : raw);
            rules.add(r);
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
            res.columnTypes.add(ColumnRule.Type.NUMERIC.name());
            ColumnRule rc = ColumnRule.of(ColumnRule.Type.NUMERIC);
            rc.rollup = ColumnRule.Rollup.NONE;
            cmps.add(CellComparer.canonical(cfg, rc));
            rules.add(rc);
            ia.add(hA.size());
            ib.add(hB.size());
            res.headersA.add(ROW_COUNT);
            res.headersB.add(ROW_COUNT);
            l.consA = new Consolidator(hA, cfg, true);
            l.consB = new Consolidator(hB, cfg, false);
        }
        l.n = cmps.size();
        l.cmp = cmps.toArray(new CellComparer[0]);
        l.idxA = ia.stream().mapToInt(Integer::intValue).toArray();
        l.idxB = ib.stream().mapToInt(Integer::intValue).toArray();
        l.names = res.compareColumns.toArray(new String[0]);
        l.numeric = new boolean[l.n];
        l.scan = new boolean[l.n];
        l.sumMask = new boolean[l.n];
        l.display = new boolean[l.n];
        l.specA = new ColumnSpec[l.n];
        l.specB = new ColumnSpec[l.n];
        int dataCols = cons ? l.n - 1 : l.n;      // row_count is synthetic: not in raw rows
        for (int i = 0; i < l.n; i++) {
            ColumnRule r = rules.get(i);
            l.numeric[i] = l.cmp[i].isNumeric();
            if (i >= dataCols) continue;
            l.specA[i] = ColumnSpec.of(cfg, r, true);
            l.specB[i] = ColumnSpec.of(cfg, r, false);
            l.scan[i] = r.typedColumn();
            l.sumMask[i] = r.effectiveRollup(l.names[i]) == ColumnRule.Rollup.SUM;
            l.display[i] = !cons && (l.specA[i].nonDefaultNumberFormat() || l.specB[i].nonDefaultNumberFormat());
            l.anyDisplay |= l.display[i];
        }
        res.numeric = l.numeric;
        res.rollupSum = l.sumMask.clone();
        res.mismatchesPerColumn = new long[l.n];
        res.parseErrorsA = new long[l.n];
        res.parseErrorsB = new long[l.n];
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

    private long partition(RowReader r, Path dir, String prefix, int partitions, int[] keyIdx, RowFilter filter,
                           DiffResult res, boolean sideA) throws IOException {
        long n = 0, bad = 0, blank = 0;
        int width = r.headers().size();
        String side = sideA ? "baseline" : "testrun";
        try (PartitionFiles.Writer w = new PartitionFiles.Writer(dir, prefix, partitions, true)) {
            String[] row;
            while ((row = r.next()) != null) {
                String k = join(row, keyIdx);
                if (filter != null && !filter.test(row, k)) continue;
                long line = r.lineNumber();
                int f = r.lastFieldCount();
                if (f >= 0 && f != width) {
                    bad++;
                    synchronized (res) {
                        if (res.badRows.size() < DiffResult.MAX_SAMPLES) res.badRows.add(new DiffResult.BadRow(side, line, f, width));
                        else res.badRowsTruncated = true;
                    }
                }
                if (isBlankKey(k)) blank++;
                w.write(partitionOf(k, partitions), row, line);
                n++;
            }
        }
        synchronized (res) {
            if (sideA) { res.badRowsA = bad; res.blankKeysA = blank; }
            else { res.badRowsB = bad; res.blankKeysB = blank; }
        }
        return n;
    }

    private static boolean isBlankKey(String k) {
        for (int i = 0; i < k.length(); i++) if (k.charAt(i) != DiffResult.SEP) return false;
        return true;
    }

    // ------------------------------------------------------------------ step 2: diff one partition
    static final class Partial {
        long dupA, dupB, matched, withDiffs, onlyA, onlyB, cellDiffs;
        long[] mism;
        BigDecimal[] totA, totB;
        List<DiffResult.RowDiff> diffRows = new ArrayList<>(), equalRows = new ArrayList<>();
        List<DiffResult.SideRow> onlyARows = new ArrayList<>(), onlyBRows = new ArrayList<>();
        Map<String, Integer> dupKeysA = new HashMap<>(), dupKeysB = new HashMap<>();
        Map<String, long[]> dupLinesA = Map.of(), dupLinesB = Map.of();
        List<Map<String, DiffResult.GroupStats>> groups = new ArrayList<>();
        long[] perrA, perrB;
        List<DiffResult.ParseError> perrSamples = new ArrayList<>();
        long matchedDup;
        int n;

        Partial(int n, int ng) {
            this.n = n;
            for (int g = 0; g < ng; g++) groups.add(new HashMap<>());
            mism = new long[n];
            totA = new BigDecimal[n];
            totB = new BigDecimal[n];
            perrA = new long[n];
            perrB = new long[n];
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
    private LinkedHashMap<String, String[]> load(Path file, Layout l, boolean sideA, Partial out) throws IOException {
        int[] keyIdx = sideA ? l.keyA : l.keyB, valIdx = sideA ? l.idxA : l.idxB;
        int[][] groupIdx = sideA ? l.groupA : l.groupB;
        Consolidator cons = sideA ? l.consA : l.consB;
        ColumnSpec[] specs = sideA ? l.specA : l.specB;
        BigDecimal[] totals = sideA ? out.totA : out.totB;
        long[] perr = sideA ? out.perrA : out.perrB;
        Map<String, Integer> dupKeys = sideA ? out.dupKeysA : out.dupKeysB;
        String side = sideA ? "baseline" : "testrun";
        boolean anyScan = false;
        for (boolean b : l.scan) anyScan |= b;

        LinkedHashMap<String, String[]> map = new LinkedHashMap<>();
        Map<String, List<String[]>> multi = cons == null ? null : new HashMap<>();
        long dups = 0;
        try (PartitionFiles.Reader r = new PartitionFiles.Reader(file); PartitionFiles.LineReader lr = new PartitionFiles.LineReader(file)) {
            String[] row;
            while ((row = r.next()) != null) {
                long line = lr.next();
                String k = join(row, keyIdx);
                String[] prev = map.putIfAbsent(k, row);
                if (prev != null) {
                    dups++;
                    dupKeys.merge(k, 2, (a, b) -> a + 1);
                    if (cons == null) continue;          // unique-key mode: first row wins (key flagged DUPLICATE)
                    multi.computeIfAbsent(k, x -> { List<String[]> li = new ArrayList<>(); li.add(prev); return li; }).add(row);
                }
                if (!anyScan) continue;
                // typed columns: count values that do not parse; totals over every raw row
                DiffResult.GroupStats[] gs = null;
                for (int i = 0; i < valIdx.length; i++) {
                    if (!l.scan[i]) continue;
                    Object v = specs[i].parse(row[valIdx[i]]);
                    if (v == ColumnSpec.ERROR) {
                        perr[i]++;
                        if (out.perrSamples.size() < DiffResult.MAX_SAMPLES)
                            out.perrSamples.add(new DiffResult.ParseError(side, l.names[i], k.replace(DiffResult.SEP, '|'), line, row[valIdx[i]]));
                    } else if (l.sumMask[i] && v instanceof BigDecimal d) {
                        totals[i] = totals[i] == null ? d : totals[i].add(d);
                        if (groupIdx.length > 0) {
                            if (gs == null) {
                                gs = new DiffResult.GroupStats[groupIdx.length];
                                for (int g = 0; g < groupIdx.length; g++) gs[g] = out.group(g, join(row, groupIdx[g]));
                            }
                            for (DiffResult.GroupStats st : gs) {
                                BigDecimal[] t = sideA ? st.totalsA : st.totalsB;
                                t[i] = t[i] == null ? d : t[i].add(d);
                            }
                        }
                    }
                }
            }
        }
        if (sideA) out.dupA = dups; else out.dupB = dups;
        if (cons != null) {
            for (var e : map.entrySet()) {
                List<String[]> rows = multi.get(e.getKey());
                e.setValue(cons.consolidate(rows == null ? List.<String[]>of(e.getValue()) : rows));
            }
        } else if (!dupKeys.isEmpty()) {
            Map<String, long[]> lines = dupLines(file, keyIdx, dupKeys);
            if (sideA) out.dupLinesA = lines; else out.dupLinesB = lines;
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

    static final int MAX_DUP_LINES = 20;

    /** Second pass, only when a partition has duplicate keys in unique-key mode: the source lines of those rows. */
    private static Map<String, long[]> dupLines(Path file, int[] keyIdx, Map<String, Integer> dupKeys) throws IOException {
        Map<String, long[]> out = new HashMap<>();
        int[] fill = new int[1];
        try (PartitionFiles.Reader r = new PartitionFiles.Reader(file); PartitionFiles.LineReader lr = new PartitionFiles.LineReader(file)) {
            String[] row;
            while ((row = r.next()) != null) {
                long line = lr.next();
                String k = join(row, keyIdx);
                Integer c = dupKeys.get(k);
                if (c == null || line < 0) continue;
                long[] a = out.computeIfAbsent(k, x -> {
                    long[] z = new long[Math.min(c, MAX_DUP_LINES) + 1];   // last slot: fill count
                    return z;
                });
                int used = (int) a[a.length - 1];
                if (used < a.length - 1) { a[used] = line; a[a.length - 1] = used + 1; }
            }
        }
        out.replaceAll((k, a) -> Arrays.copyOf(a, (int) a[a.length - 1]));
        return out;
    }

    private static String[] display(String[] row, int[] idx, Layout l, boolean sideA) {
        String[] out = pick(row, idx);
        if (!l.anyDisplay) return out;
        for (int i = 0; i < out.length; i++) {
            if (!l.display[i]) continue;
            Object v = (sideA ? l.specA : l.specB)[i].parse(out[i]);
            if (v instanceof BigDecimal d) out[i] = BigDecimalUtil.plain(d);
        }
        return out;
    }

    /** Full side row with compare-column values in canonical form where the format is non-default. */
    private static String[] displayRow(String[] row, Layout l, boolean sideA) {
        if (!l.anyDisplay) return row;
        String[] out = row.clone();
        int[] idx = sideA ? l.idxA : l.idxB;
        for (int i = 0; i < idx.length; i++) {
            if (!l.display[i] || idx[i] >= out.length) continue;
            Object v = (sideA ? l.specA : l.specB)[i].parse(out[idx[i]]);
            if (v instanceof BigDecimal d) out[idx[i]] = BigDecimalUtil.plain(d);
        }
        return out;
    }

    private static long kept(Partial p) {
        return (long) p.diffRows.size() + p.onlyARows.size() + p.onlyBRows.size();
    }

    private Partial diffPartition(Path dir, int p, Layout l, EngineSettings st) {
        int ng = l.groupA.length;
        Partial out = new Partial(l.n, ng);
        boolean unique = l.consA == null;
        try {
            Map<String, String[]> mapA = load(dir.resolve("a-" + p + ".bin"), l, true, out);
            Map<String, String[]> mapB = load(dir.resolve("b-" + p + ".bin"), l, false, out);
            boolean anyDup = unique && !(out.dupKeysA.isEmpty() && out.dupKeysB.isEmpty());
            int[] scratch = new int[l.n];
            for (var e : mapB.entrySet()) {
                String k = e.getKey();
                String[] row = e.getValue();
                String[] gB = groupValues(row, l.groupB);
                String[] a = mapA.remove(k);
                boolean dup = anyDup && (out.dupKeysA.containsKey(k) || out.dupKeysB.containsKey(k));
                if (a == null) {
                    out.onlyB++;
                    for (int g = 0; g < ng; g++) out.group(g, gB[g]).onlyB++;
                    if (out.onlyBRows.size() < st.maxDetailRows && kept(out) < l.detailQuota)
                        out.onlyBRows.add(new DiffResult.SideRow(pick(row, l.keyB), gB, displayRow(row, l, false), dup));
                    continue;
                }
                out.matched++;
                if (dup) out.matchedDup++;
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
                    if (out.diffRows.size() < st.maxDetailRows && kept(out) < l.detailQuota)
                        out.diffRows.add(new DiffResult.RowDiff(pick(a, l.keyA), gA, gB, display(a, l.idxA, l, true), display(row, l.idxB, l, false),
                                Arrays.copyOf(scratch, nm), dup));
                } else if (out.equalRows.size() < st.maxEqualRows && out.equalRows.size() < l.equalQuota) {
                    out.equalRows.add(new DiffResult.RowDiff(pick(a, l.keyA), gA, gB, display(a, l.idxA, l, true), display(row, l.idxB, l, false), new int[0], dup));
                }
            }
            for (var e : mapA.entrySet()) {
                String[] a = e.getValue();
                boolean dup = anyDup && out.dupKeysA.containsKey(e.getKey());
                out.onlyA++;
                String[] gA = groupValues(a, l.groupA);
                for (int g = 0; g < ng; g++) out.group(g, gA[g]).onlyA++;
                if (out.onlyARows.size() < st.maxDetailRows && kept(out) < l.detailQuota)
                    out.onlyARows.add(new DiffResult.SideRow(pick(a, l.keyA), gA, displayRow(a, l, true), dup));
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return out;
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
            r.matchedDuplicateKeys += p.matchedDup;
            for (int i = 0; i < p.mism.length; i++) {
                r.mismatchesPerColumn[i] += p.mism[i];
                r.parseErrorsA[i] += p.perrA[i];
                r.parseErrorsB[i] += p.perrB[i];
            }
            r.parseErrorSamplesTruncated |= addCapped(r.parseErrorSamples, p.perrSamples, DiffResult.MAX_SAMPLES)
                    || p.perrSamples.size() < DiffResult.sum(p.perrA) + DiffResult.sum(p.perrB);
            addAll(r.totalsA, p.totA);
            addAll(r.totalsB, p.totB);
            r.diffRowsTruncated |= addCapped(r.diffRows, p.diffRows, st.maxDetailRows) || p.diffRows.size() < p.withDiffs;
            r.equalRowsTruncated |= addCapped(r.equalRows, p.equalRows, st.maxEqualRows) || p.equalRows.size() < p.matched - p.withDiffs;
            r.onlyATruncated |= addCapped(r.onlyARows, p.onlyARows, st.maxDetailRows) || p.onlyARows.size() < p.onlyA;
            r.onlyBTruncated |= addCapped(r.onlyBRows, p.onlyBRows, st.maxDetailRows) || p.onlyBRows.size() < p.onlyB;
            for (var e : p.dupKeysA.entrySet()) addDup("baseline", e.getKey(), e.getValue(), p.dupLinesA.get(e.getKey()));
            for (var e : p.dupKeysB.entrySet()) addDup("testrun", e.getKey(), e.getValue(), p.dupLinesB.get(e.getKey()));
            for (int gi = 0; gi < p.groups.size(); gi++) {
                Map<String, DiffResult.GroupStats> into = r.groups.get(gi);
                for (var e : p.groups.get(gi).entrySet()) {
                    DiffResult.GroupStats g = into.get(e.getKey());
                    if (g == null) into.put(e.getKey(), e.getValue());
                    else g.merge(e.getValue());
                }
            }
        }

        private void addDup(String side, String key, int count, long[] lines) {
            if (r.duplicates.size() < MAX_DUP_KEYS)
                r.duplicates.add(new DiffResult.DuplicateKey(side, key.replace(DiffResult.SEP, '|'), count, lines == null ? new long[0] : lines));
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
