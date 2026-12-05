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
    /** Column totals over all (de-duplicated) rows of each side; null entries for text columns and rollup NONE. */
    public BigDecimal[] totalsA = new BigDecimal[0];
    public BigDecimal[] totalsB = new BigDecimal[0];
    /** Per compare column: true when totals are computed (numeric with rollup SUM); false = show no total. */
    public boolean[] rollupSum = new boolean[0];
    /** Per compare column: effective type name (TEXT, NUMERIC, DATE, DATETIME, BOOLEAN). */
    public List<String> columnTypes = new ArrayList<>();

    // ---- data quality (M2): nothing is dropped or guessed silently
    /** Per compare column: values that did not parse under the column's type/format, per side (all rows read). */
    public long[] parseErrorsA = new long[0];
    public long[] parseErrorsB = new long[0];
    /** First unparseable values (capped at {@link #MAX_SAMPLES}). */
    public List<ParseError> parseErrorSamples = new ArrayList<>();
    public boolean parseErrorSamplesTruncated;
    /** Rows whose number of fields differs from the header (they are padded/truncated and still compared). */
    public long badRowsA, badRowsB;
    public List<BadRow> badRows = new ArrayList<>();
    public boolean badRowsTruncated;
    /** Rows whose key columns are all blank. */
    public long blankKeysA, blankKeysB;
    /** Unique-key mode: matched keys that had more than one row on either side (only the first row was compared). */
    public long matchedDuplicateKeys;
    /** Charset used to read each side ("auto" resolves to the detected one); null for Excel. */
    public String encodingA, encodingB;

    public static final int MAX_SAMPLES = 1000;

    public List<RowDiff> diffRows = new ArrayList<>();
    public List<RowDiff> equalRows = new ArrayList<>();
    public List<SideRow> onlyARows = new ArrayList<>();
    public List<SideRow> onlyBRows = new ArrayList<>();
    public List<DuplicateKey> duplicates = new ArrayList<>();
    public boolean diffRowsTruncated, equalRowsTruncated, onlyATruncated, onlyBTruncated, duplicatesTruncated;
    /** Estimated heap per kept row and the row budgets that came from the detail-memory budget (0 = none). */
    public long detailRowBytes, detailRowBudget, equalRowBudget;

    /** Per grouping: group value (columns joined by SEP) -> stats. */
    public List<Map<String, GroupStats>> groups = new ArrayList<>();

    public int groupingIndex(String name) { return groupingNames.indexOf(name); }

    /** True when some rows with differences (changed, removed or added) were not kept as detail rows. */
    public boolean issuesTruncated() {
        return issuesNotKept() > 0;
    }

    /**
     * Rows with differences (changed, removed, added) that the engine counted but did not keep as detail rows
     * (memory / row cap). They cannot be reviewed row by row; counts and totals still include them.
     */
    public long issuesNotKept() {
        return Math.max(0, matchedWithDiffs - diffRows.size()) + Math.max(0, onlyInA - onlyARows.size())
                + Math.max(0, onlyInB - onlyBRows.size());
    }

    public int partitions;
    public int threads;
    public long elapsedMs;

    public String status() {
        boolean match = rowsA == rowsB && onlyInA == 0 && onlyInB == 0 && matchedWithDiffs == 0
                && (allowDuplicateKeys || (duplicateKeysA == 0 && duplicateKeysB == 0)) && columnsOnlyInA.isEmpty() && columnsOnlyInB.isEmpty();
        return match ? "MATCH" : "DIFF";
    }

    /**
     * Overall data-quality verdict: ERRORS (bad rows, unparseable values, or a compared column of the baseline missing
     * from the test run), WARNINGS (duplicate keys in unique-key mode, blank keys, new columns in the test run), or CLEAN.
     */
    public String dataQuality() {
        String rows = rowDataQuality();
        if (rows.equals("ERRORS") || !columnsOnlyInA.isEmpty()) return "ERRORS";
        if (rows.equals("WARNINGS") || !columnsOnlyInB.isEmpty()) return "WARNINGS";
        return "CLEAN";
    }

    /** Data-quality verdict of the rows only (bad rows, unparseable values, duplicate / blank keys), without the schema. */
    public String rowDataQuality() {
        if (badRowsA + badRowsB > 0 || sum(parseErrorsA) + sum(parseErrorsB) > 0) return "ERRORS";
        if ((!allowDuplicateKeys && duplicateKeysA + duplicateKeysB > 0) || blankKeysA + blankKeysB > 0) return "WARNINGS";
        return "CLEAN";
    }

    /**
     * Schema check of the compared (not ignored, not key) columns: MISSING_COLUMNS when a column of the baseline is
     * not in the test run (a vanished output such as rwa, or a renamed column), NEW_COLUMNS when the test run only adds
     * columns, else OK.
     */
    public String schemaStatus() {
        return !columnsOnlyInA.isEmpty() ? "MISSING_COLUMNS" : !columnsOnlyInB.isEmpty() ? "NEW_COLUMNS" : "OK";
    }

    /** Counts behind {@link #dataQuality()}, for the API / UI. */
    public Map<String, Object> dataQualitySummary() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("verdict", dataQuality());
        m.put("rowVerdict", rowDataQuality());
        m.put("schema", schemaStatus());
        m.put("columnsMissingInTestRun", columnsOnlyInA);
        m.put("columnsNewInTestRun", columnsOnlyInB);
        m.put("duplicateKeysA", duplicateKeysA);
        m.put("duplicateKeysB", duplicateKeysB);
        m.put("duplicateKeysExpected", allowDuplicateKeys);
        m.put("matchedDuplicateKeys", matchedDuplicateKeys);
        m.put("badRowsA", badRowsA);
        m.put("badRowsB", badRowsB);
        m.put("blankKeysA", blankKeysA);
        m.put("blankKeysB", blankKeysB);
        m.put("parseErrorsA", sum(parseErrorsA));
        m.put("parseErrorsB", sum(parseErrorsB));
        Map<String, Map<String, Long>> perCol = new LinkedHashMap<>();
        for (int i = 0; i < compareColumns.size() && i < parseErrorsA.length; i++)
            if (parseErrorsA[i] + parseErrorsB[i] > 0) {
                Map<String, Long> c = new LinkedHashMap<>();
                c.put("A", parseErrorsA[i]);
                c.put("B", parseErrorsB[i]);
                perCol.put(compareColumns.get(i), c);
            }
        m.put("parseErrorsByColumn", perCol);
        m.put("encodingA", encodingA);
        m.put("encodingB", encodingB);
        // samples with line numbers (side A = baseline, B = test run)
        List<Map<String, Object>> pe = new ArrayList<>();
        for (ParseError x : parseErrorSamples) {
            if (pe.size() >= 200) break;
            Map<String, Object> e = new LinkedHashMap<>();
            e.put("side", side(x.side()));
            e.put("column", x.column());
            e.put("key", x.key());
            e.put("line", x.line());
            e.put("value", x.value());
            pe.add(e);
        }
        m.put("parseErrorSamples", pe);
        m.put("parseErrorSamplesTruncated", parseErrorSamplesTruncated || parseErrorSamples.size() > pe.size());
        List<Map<String, Object>> br = new ArrayList<>();
        for (BadRow x : badRows) {
            if (br.size() >= 200) break;
            Map<String, Object> e = new LinkedHashMap<>();
            e.put("side", side(x.side()));
            e.put("line", x.line());
            e.put("fields", x.fields());
            e.put("expected", x.expected());
            br.add(e);
        }
        m.put("badRows", br);
        m.put("badRowsTruncated", badRowsTruncated || badRows.size() > br.size());
        return m;
    }

    /** "A" for the baseline side, "B" for the test run (engine records use baseline / testrun). */
    public static String side(String s) {
        if (s == null) return null;
        return s.equalsIgnoreCase("baseline") || s.equalsIgnoreCase("a") ? "A" : s.equalsIgnoreCase("testrun") || s.equalsIgnoreCase("b") ? "B" : s;
    }

    /** True when column i has totals (numeric, rollup SUM). */
    public boolean hasTotal(int i) {
        return i < rollupSum.length ? rollupSum[i] : i < numeric.length && numeric[i];
    }

    static long sum(long[] a) {
        long s = 0;
        if (a != null) for (long v : a) s += v;
        return s;
    }

    /**
     * A matched key. a/b hold the compared column values; mismatch holds indexes into compareColumns.
     * duplicate: unique-key mode and the key had more than one row on a side (status DUPLICATE; the first row was compared).
     */
    public record RowDiff(String[] keyValues, String[] groupsA, String[] groupsB, String[] a, String[] b, int[] mismatch, boolean duplicate) {
        public RowDiff(String[] keyValues, String[] groupsA, String[] groupsB, String[] a, String[] b, int[] mismatch) {
            this(keyValues, groupsA, groupsB, a, b, mismatch, false);
        }
    }

    /** A key present on one side only. row is the full row in that side's header order. duplicate as in RowDiff. */
    public record SideRow(String[] keyValues, String[] groups, String[] row, boolean duplicate) {
        public SideRow(String[] keyValues, String[] groups, String[] row) {
            this(keyValues, groups, row, false);
        }
    }

    /** A key with count rows on one side. lines: source line numbers of those rows (first 20; empty if not tracked). */
    public record DuplicateKey(String side, String key, int count, long[] lines) {
        public DuplicateKey(String side, String key, int count) {
            this(side, key, count, new long[0]);
        }
    }

    /** A value that did not parse. side "baseline" / "testrun"; key with columns joined by '|'; line -1 if unknown. */
    public record ParseError(String side, String column, String key, long line, String value) {}

    /** A row with the wrong number of fields. */
    public record BadRow(String side, long line, int fields, int expected) {}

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
