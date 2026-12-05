package com.recon.engine;

import org.apache.commons.csv.CSVFormat;
import org.apache.commons.csv.CSVParser;
import org.apache.commons.csv.CSVRecord;
import org.apache.poi.ss.usermodel.*;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.Reader;
import java.math.BigDecimal;
import java.nio.charset.Charset;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;

/** Opens CSV / delimited text / Excel files as streaming RowReaders. */
public final class DatasetReaders {
    private DatasetReaders() {}

    public static boolean isExcel(String fileName) {
        String n = fileName.toLowerCase(Locale.ROOT);
        return n.endsWith(".xlsx") || n.endsWith(".xlsm") || n.endsWith(".xls");
    }

    public static RowReader open(Path file, String originalName, FeedConfig cfg) throws IOException {
        String name = originalName == null ? file.getFileName().toString() : originalName;
        if (isExcel(name)) return new ExcelReader(file, cfg.sheet);
        String delim = resolveDelimiter(cfg.delimiter, file, cfg.encoding);
        return new CsvReader(file, delim, cfg.encoding);
    }

    /** "auto"/blank -> sniffed from the header line; "tab"/"\t" -> TAB; "pipe" -> "|"; otherwise as given. */
    public static String resolveDelimiter(String d, Path file, String encoding) throws IOException {
        if (d != null) {
            String t = d.toLowerCase(Locale.ROOT);
            switch (t) {
                case "tab", "\\t", "\t": return "\t";
                case "pipe": return "|";
                case "comma": return ",";
                case "semicolon": return ";";
                case "", "auto": break;
                default: return d;
            }
        }
        try (BufferedReader r = Files.newBufferedReader(file, charset(encoding))) {
            String line = r.readLine();
            if (line == null) return ",";
            String best = ",";
            int bestCount = 0;
            for (String c : new String[]{",", "|", "\t", ";"}) {
                int n = line.split(java.util.regex.Pattern.quote(c), -1).length - 1;
                if (n > bestCount) { best = c; bestCount = n; }
            }
            return best;
        }
    }

    private static Charset charset(String enc) {
        return Charset.forName(enc == null || enc.isBlank() ? "UTF-8" : enc);
    }

    static String clean(String h) {
        if (h == null) return "";
        if (!h.isEmpty() && h.charAt(0) == '﻿') h = h.substring(1);
        return h.trim();
    }

    // ------------------------------------------------------------------ CSV / delimited text
    static final class CsvReader implements RowReader {
        private final CSVParser parser;
        private final Iterator<CSVRecord> it;
        private final List<String> headers = new ArrayList<>();

        CsvReader(Path file, String delimiter, String encoding) throws IOException {
            Reader r = Files.newBufferedReader(file, charset(encoding));
            CSVFormat fmt = CSVFormat.DEFAULT.builder()
                    .setDelimiter(delimiter)
                    .setIgnoreEmptyLines(true)
                    .setIgnoreSurroundingSpaces(false)
                    .get();
            parser = CSVParser.builder().setReader(r).setFormat(fmt).get();
            it = parser.iterator();
            if (it.hasNext()) for (String h : it.next()) headers.add(clean(h));
        }

        public List<String> headers() { return headers; }

        public String[] next() {
            if (!it.hasNext()) return null;
            CSVRecord rec = it.next();
            String[] row = new String[headers.size()];
            for (int i = 0; i < row.length; i++) row[i] = i < rec.size() ? rec.get(i) : "";
            return row;
        }

        public void close() throws IOException { parser.close(); }
    }

    // ------------------------------------------------------------------ Excel (max ~1M rows per sheet by Excel's own limit)
    static final class ExcelReader implements RowReader {
        private final Workbook wb;
        private final Iterator<Row> rows;
        private final List<String> headers = new ArrayList<>();
        private final DataFormatter fmt = new DataFormatter(Locale.ROOT);
        private final FormulaEvaluator eval;

        ExcelReader(Path file, String sheetName) throws IOException {
            wb = WorkbookFactory.create(file.toFile(), null, true);
            Sheet sh = (sheetName == null || sheetName.isBlank()) ? wb.getSheetAt(0) : wb.getSheet(sheetName);
            if (sh == null) throw new IOException("Sheet '" + sheetName + "' not found");
            eval = wb.getCreationHelper().createFormulaEvaluator();
            rows = sh.iterator();
            while (rows.hasNext()) {
                Row r = rows.next();
                List<String> h = cells(r, r.getLastCellNum());
                if (h.stream().anyMatch(s -> !s.isBlank())) {
                    int last = h.size();
                    while (last > 0 && h.get(last - 1).isBlank()) last--;
                    for (int i = 0; i < last; i++) headers.add(clean(h.get(i)));
                    break;
                }
            }
        }

        private List<String> cells(Row r, int n) {
            List<String> out = new ArrayList<>(Math.max(n, 0));
            for (int i = 0; i < n; i++) out.add(value(r.getCell(i)));
            return out;
        }

        private String value(Cell c) {
            if (c == null) return "";
            CellType t = c.getCellType() == CellType.FORMULA ? eval.evaluateFormulaCell(c) : c.getCellType();
            if (t == CellType.NUMERIC) {
                if (DateUtil.isCellDateFormatted(c)) return fmt.formatCellValue(c, eval);
                // raw value, not the displayed (possibly rounded) format
                return CellComparer.plain(BigDecimal.valueOf(c.getNumericCellValue()));
            }
            if (t == CellType.BOOLEAN) return String.valueOf(c.getBooleanCellValue());
            if (t == CellType.STRING) return c.getRichStringCellValue().getString();
            if (t == CellType.ERROR) return "#ERR";
            return "";
        }

        public List<String> headers() { return headers; }

        public String[] next() {
            while (rows.hasNext()) {
                Row r = rows.next();
                List<String> v = cells(r, headers.size());
                if (v.stream().allMatch(String::isBlank)) continue;
                return v.toArray(new String[0]);
            }
            return null;
        }

        public void close() throws IOException { wb.close(); }
    }

    public static List<String> sheetNames(Path file) throws IOException {
        try (Workbook wb = WorkbookFactory.create(file.toFile(), null, true)) {
            List<String> s = new ArrayList<>();
            for (int i = 0; i < wb.getNumberOfSheets(); i++) s.add(wb.getSheetName(i));
            return s;
        }
    }
}
