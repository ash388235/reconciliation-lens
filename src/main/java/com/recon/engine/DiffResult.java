package com.recon.engine;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Outcome of a diff. Counts are exact; detail row lists may be capped (see *Truncated flags). */
public class DiffResult {
    public static final char SEP = '\u001F';

    public String feedName;
    public String baselineFile;
    public String testrunFile;

    public List<String> keyColumns = new ArrayList<>();
    /** Grouping names and their columns, in request order. Arrays of groups below are indexed the same way. */
    public List<String> groupingNames = new ArrayList<>();
    public List<List<String>> groupingColumns = new ArrayList<>();
    /** Columns compared, in baseline order. Arrays below are indexed the same way. */
    public List<String> compareColumns = new ArrayList<>();
    public List<String> columnRules = new ArrayList<>();
    public boolean[] numeric = new boolean[0];
    public List<String> headersA = new ArrayList<>();
    public List<String> headersB = new ArrayList<>();
    public List<String> columnsOnlyInA = new ArrayList<>();
    public List<String> columnsOnlyInB = new ArrayList<>();
    public List<String> columnsIgnored = new ArrayList<>();

    /** Rows sharing a key were consolidated into one row per key (duplicates are expected, not an error). */
    public boolean allowDuplicateKeys;
    public long rowsA, rowsB;
    public long duplicateKeysA, duplicateKeysB;
    public long matchedKeys, matchedWithDiffs, matchedEqual;
    public long onlyInA, onlyInB;
    public long cellDiffs;
    public long[] mismatchesPerColumn = new long[0];
    /** Column totals over all (de-duplicated) rows of each side; null entries for text columns. */
    public BigDecimal[] totalsA = new BigDecimal[0];
    public BigDecimal[] totalsB = new BigDecimal[0];

    public List<RowDiff> diffRows = new ArrayList<>();
    public List<RowDiff> equalRows = new ArrayList<>();
    public List<SideRow> onlyARows = new ArrayList<>();
    public List<SideRow> onlyBRows = new ArrayList<>();
    public List<DuplicateKey> duplicates = new ArrayList<>();
    public boolean diffRowsTruncated, equalRowsTruncated, onlyATruncated, onlyBTruncated, duplicatesTruncated;

    /** Per grouping: group value (columns joined by SEP) -> stats. */
    public List<Map<String, GroupStats>> groups = new ArrayList<>();

    public int groupingIndex(String name) { return groupingNames.indexOf(name); }

    public int partitions;
    public int threads;
    public long elapsedMs;

    public String status() {
        boolean match = rowsA == rowsB && onlyInA == 0 && onlyInB == 0 && matchedWithDiffs == 0
                && (allowDuplicateKeys || (duplicateKeysA == 0 && duplicateKeysB == 0)) && columnsOnlyInA.isEmpty() && columnsOnlyInB.isEmpty();
        return match ? "MATCH" : "DIFF";
    }

    /** A matched key. a/b hold the compared column values; mismatch holds indexes into compareColumns. */
    public record RowDiff(String[] keyValues, String[] groupsA, String[] groupsB, String[] a, String[] b, int[] mismatch) {}

    /** A key present on one side only. row is the full row in that side's header order. */
    public record SideRow(String[] keyValues, String[] groups, String[] row) {}

    public record DuplicateKey(String side, String key, int count) {}

    public static class GroupStats {
        public long rowsA, rowsB, matched, withDiffs, onlyA, onlyB;
        public BigDecimal[] totalsA, totalsB;

        public GroupStats(int n) {
            totalsA = new BigDecimal[n];
            totalsB = new BigDecimal[n];
        }

        void merge(GroupStats o) {
            rowsA += o.rowsA; rowsB += o.rowsB; matched += o.matched; withDiffs += o.withDiffs;
            onlyA += o.onlyA; onlyB += o.onlyB;
            DiffEngine.addAll(totalsA, o.totalsA);
            DiffEngine.addAll(totalsB, o.totalsB);
        }
    }
}
