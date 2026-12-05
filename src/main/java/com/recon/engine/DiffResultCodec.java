package com.recon.engine;

import java.io.*;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/**
 * Compact, versioned binary format for a {@link DiffResult} (gzip'd). Used to dump finished results to the result
 * store and reload them on any server, and is the shape a remote diff worker would ship back to a coordinator.
 * About 40-80 MB for a result with 1M detail rows of ~15 columns; writes/reads at tens of MB/s.
 */
public final class DiffResultCodec {
    private static final int MAGIC = 0x52454344;   // "RECD"
    private static final int VERSION = 1;

    private DiffResultCodec() {}

    public static void write(DiffResult r, OutputStream raw) throws IOException {
        GZIPOutputStream gz = new GZIPOutputStream(raw, 1 << 16) {
            { def.setLevel(java.util.zip.Deflater.BEST_SPEED); }
        };
        DataOutputStream o = new DataOutputStream(new BufferedOutputStream(gz, 1 << 16));
        o.writeInt(MAGIC);
        o.writeInt(VERSION);
        str(o, r.feedName); str(o, r.baselineFile); str(o, r.testrunFile);
        strs(o, r.keyColumns);
        strs(o, r.groupingNames);
        o.writeInt(r.groupingColumns.size());
        for (List<String> g : r.groupingColumns) strs(o, g);
        strs(o, r.compareColumns);
        strs(o, r.columnRules);
        o.writeInt(r.numeric.length);
        for (boolean b : r.numeric) o.writeBoolean(b);
        strs(o, r.headersA); strs(o, r.headersB);
        strs(o, r.columnsOnlyInA); strs(o, r.columnsOnlyInB); strs(o, r.columnsIgnored);
        o.writeBoolean(r.allowDuplicateKeys);
        for (long v : new long[]{r.rowsA, r.rowsB, r.duplicateKeysA, r.duplicateKeysB, r.matchedKeys, r.matchedWithDiffs,
                r.matchedEqual, r.onlyInA, r.onlyInB, r.cellDiffs}) o.writeLong(v);
        o.writeInt(r.mismatchesPerColumn.length);
        for (long v : r.mismatchesPerColumn) o.writeLong(v);
        decs(o, r.totalsA); decs(o, r.totalsB);
        o.writeInt(r.diffRows.size());
        for (DiffResult.RowDiff d : r.diffRows) rowDiff(o, d);
        o.writeInt(r.equalRows.size());
        for (DiffResult.RowDiff d : r.equalRows) rowDiff(o, d);
        o.writeInt(r.onlyARows.size());
        for (DiffResult.SideRow s : r.onlyARows) sideRow(o, s);
        o.writeInt(r.onlyBRows.size());
        for (DiffResult.SideRow s : r.onlyBRows) sideRow(o, s);
        o.writeInt(r.duplicates.size());
        for (DiffResult.DuplicateKey d : r.duplicates) { str(o, d.side()); str(o, d.key()); o.writeInt(d.count()); }
        for (boolean b : new boolean[]{r.diffRowsTruncated, r.equalRowsTruncated, r.onlyATruncated, r.onlyBTruncated, r.duplicatesTruncated})
            o.writeBoolean(b);
        o.writeInt(r.groups.size());
        for (Map<String, DiffResult.GroupStats> m : r.groups) {
            o.writeInt(m.size());
            for (var e : m.entrySet()) {
                str(o, e.getKey());
                DiffResult.GroupStats g = e.getValue();
                for (long v : new long[]{g.rowsA, g.rowsB, g.matched, g.withDiffs, g.onlyA, g.onlyB}) o.writeLong(v);
                decs(o, g.totalsA); decs(o, g.totalsB);
            }
        }
        o.writeInt(r.partitions); o.writeInt(r.threads); o.writeLong(r.elapsedMs);
        o.writeInt(MAGIC);
        o.flush();
        gz.finish();
        raw.flush();
    }

    public static DiffResult read(InputStream raw) throws IOException {
        DataInputStream in = new DataInputStream(new BufferedInputStream(new GZIPInputStream(raw, 1 << 16), 1 << 16));
        if (in.readInt() != MAGIC) throw new IOException("Not a stored diff result");
        int v = in.readInt();
        if (v != VERSION) throw new IOException("Unsupported stored diff result version " + v);
        DiffResult r = new DiffResult();
        r.feedName = str(in); r.baselineFile = str(in); r.testrunFile = str(in);
        r.keyColumns = strs(in);
        r.groupingNames = strs(in);
        int ng = in.readInt();
        r.groupingColumns = new ArrayList<>(ng);
        for (int i = 0; i < ng; i++) r.groupingColumns.add(strs(in));
        r.compareColumns = strs(in);
        r.columnRules = strs(in);
        r.numeric = new boolean[in.readInt()];
        for (int i = 0; i < r.numeric.length; i++) r.numeric[i] = in.readBoolean();
        r.headersA = strs(in); r.headersB = strs(in);
        r.columnsOnlyInA = strs(in); r.columnsOnlyInB = strs(in); r.columnsIgnored = strs(in);
        r.allowDuplicateKeys = in.readBoolean();
        r.rowsA = in.readLong(); r.rowsB = in.readLong(); r.duplicateKeysA = in.readLong(); r.duplicateKeysB = in.readLong();
        r.matchedKeys = in.readLong(); r.matchedWithDiffs = in.readLong(); r.matchedEqual = in.readLong();
        r.onlyInA = in.readLong(); r.onlyInB = in.readLong(); r.cellDiffs = in.readLong();
        r.mismatchesPerColumn = new long[in.readInt()];
        for (int i = 0; i < r.mismatchesPerColumn.length; i++) r.mismatchesPerColumn[i] = in.readLong();
        r.totalsA = decs(in); r.totalsB = decs(in);
        r.diffRows = rowDiffs(in);
        r.equalRows = rowDiffs(in);
        r.onlyARows = sideRows(in);
        r.onlyBRows = sideRows(in);
        int nd = in.readInt();
        r.duplicates = new ArrayList<>(nd);
        for (int i = 0; i < nd; i++) r.duplicates.add(new DiffResult.DuplicateKey(str(in), str(in), in.readInt()));
        r.diffRowsTruncated = in.readBoolean(); r.equalRowsTruncated = in.readBoolean(); r.onlyATruncated = in.readBoolean();
        r.onlyBTruncated = in.readBoolean(); r.duplicatesTruncated = in.readBoolean();
        int gs = in.readInt();
        r.groups = new ArrayList<>(gs);
        for (int i = 0; i < gs; i++) {
            int n = in.readInt();
            Map<String, DiffResult.GroupStats> m = new HashMap<>(Math.max(16, n * 4 / 3 + 1));
            for (int j = 0; j < n; j++) {
                String k = str(in);
                DiffResult.GroupStats g = new DiffResult.GroupStats(0);
                g.rowsA = in.readLong(); g.rowsB = in.readLong(); g.matched = in.readLong(); g.withDiffs = in.readLong();
                g.onlyA = in.readLong(); g.onlyB = in.readLong();
                g.totalsA = decs(in); g.totalsB = decs(in);
                m.put(k, g);
            }
            r.groups.add(m);
        }
        r.partitions = in.readInt(); r.threads = in.readInt(); r.elapsedMs = in.readLong();
        if (in.readInt() != MAGIC) throw new IOException("Stored diff result is truncated");
        return r;
    }

    // ------------------------------------------------------------------ primitives
    private static void str(DataOutputStream o, String s) throws IOException {
        if (s == null) { o.writeInt(-1); return; }
        byte[] b = s.getBytes(StandardCharsets.UTF_8);
        o.writeInt(b.length);
        o.write(b);
    }

    private static String str(DataInputStream in) throws IOException {
        int n = in.readInt();
        if (n < 0) return null;
        byte[] b = new byte[n];
        in.readFully(b);
        return new String(b, StandardCharsets.UTF_8);
    }

    private static void strs(DataOutputStream o, List<String> l) throws IOException {
        o.writeInt(l == null ? -1 : l.size());
        if (l != null) for (String s : l) str(o, s);
    }

    private static List<String> strs(DataInputStream in) throws IOException {
        int n = in.readInt();
        List<String> l = new ArrayList<>(Math.max(n, 0));
        for (int i = 0; i < n; i++) l.add(str(in));
        return l;
    }

    private static void arr(DataOutputStream o, String[] a) throws IOException {
        o.writeInt(a == null ? -1 : a.length);
        if (a != null) for (String s : a) str(o, s);
    }

    private static String[] arr(DataInputStream in) throws IOException {
        int n = in.readInt();
        if (n < 0) return null;
        String[] a = new String[n];
        for (int i = 0; i < n; i++) a[i] = str(in);
        return a;
    }

    private static void decs(DataOutputStream o, BigDecimal[] a) throws IOException {
        o.writeInt(a == null ? -1 : a.length);
        if (a != null) for (BigDecimal d : a) str(o, d == null ? null : d.toString());
    }

    private static BigDecimal[] decs(DataInputStream in) throws IOException {
        int n = in.readInt();
        if (n < 0) return null;
        BigDecimal[] a = new BigDecimal[n];
        for (int i = 0; i < n; i++) { String s = str(in); a[i] = s == null ? null : new BigDecimal(s); }
        return a;
    }

    private static void rowDiff(DataOutputStream o, DiffResult.RowDiff d) throws IOException {
        arr(o, d.keyValues()); arr(o, d.groupsA()); arr(o, d.groupsB()); arr(o, d.a()); arr(o, d.b());
        int[] m = d.mismatch();
        o.writeInt(m.length);
        for (int i : m) o.writeInt(i);
    }

    private static List<DiffResult.RowDiff> rowDiffs(DataInputStream in) throws IOException {
        int n = in.readInt();
        List<DiffResult.RowDiff> l = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            String[] k = arr(in), ga = arr(in), gb = arr(in), a = arr(in), b = arr(in);
            int[] m = new int[in.readInt()];
            for (int j = 0; j < m.length; j++) m[j] = in.readInt();
            l.add(new DiffResult.RowDiff(k, ga, gb, a, b, m));
        }
        return l;
    }

    private static void sideRow(DataOutputStream o, DiffResult.SideRow s) throws IOException {
        arr(o, s.keyValues()); arr(o, s.groups()); arr(o, s.row());
    }

    private static List<DiffResult.SideRow> sideRows(DataInputStream in) throws IOException {
        int n = in.readInt();
        List<DiffResult.SideRow> l = new ArrayList<>(n);
        for (int i = 0; i < n; i++) l.add(new DiffResult.SideRow(arr(in), arr(in), arr(in)));
        return l;
    }
}
