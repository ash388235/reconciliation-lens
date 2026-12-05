package com.recon.engine;

import org.apache.commons.csv.CSVFormat;
import org.apache.commons.csv.CSVParser;
import org.apache.commons.csv.CSVRecord;
import org.apache.poi.ss.usermodel.*;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.Reader;
import java.io.UncheckedIOException;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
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
        if (isExcel(name)) return new ExcelReader(file, cfg.sheet, cfg);
        Charset cs = charsetFor(file, cfg.encoding);
        String delim = resolveDelimiter(cfg.delimiter, file, cs.name());
        return new CsvReader(file, name, delim, cs);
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
        Charset cs = charsetFor(file, encoding);
        try (BufferedReader r = Files.newBufferedReader(file, cs)) {
            String line;
            try {
                line = r.readLine();
            } catch (CharacterCodingException e) {
                throw decodeError(file.getFileName().toString(), cs, 1, e);
            }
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

    // ------------------------------------------------------------------ encodings
    private static final Map<String, Charset> DETECTED = new ConcurrentHashMap<>();

    /**
     * Charset for a text file. "auto" (or blank): UTF-8 / UTF-16 byte-order mark if present, else UTF-8 when every byte
     * sequence in the file is valid UTF-8, else windows-1252 (a superset of ISO-8859-1 for printable characters).
     * Aliases: "UTF-8 BOM", "latin-1", "cp1252".
     */
    public static Charset charsetFor(Path file, String encoding) throws IOException {
        String e = encoding == null ? "" : encoding.trim();
        String l = e.toLowerCase(Locale.ROOT).replace('_', '-');
        switch (l) {
            case "", "auto", "detect": return detect(file);
            case "utf-8 bom", "utf-8-bom", "utf8-bom", "utf8bom", "utf-8bom": return StandardCharsets.UTF_8;
            case "latin-1", "latin1": return StandardCharsets.ISO_8859_1;
            case "cp1252", "windows1252", "win-1252", "ansi": return Charset.forName("windows-1252");
            default:
                try {
                    return Charset.forName(e);
                } catch (IllegalArgumentException x) {
                    throw new IllegalArgumentException("Unknown encoding '" + encoding + "'. Use auto, UTF-8, ISO-8859-1, windows-1252 or UTF-16.");
                }
        }
    }

    static Charset detect(Path file) throws IOException {
        String cacheKey = file.toAbsolutePath() + "|" + Files.size(file) + "|" + Files.getLastModifiedTime(file).toMillis();
        Charset c = DETECTED.get(cacheKey);
        if (c != null) return c;
        c = sniff(file);
        if (DETECTED.size() > 1000) DETECTED.clear();
        DETECTED.put(cacheKey, c);
        return c;
    }

    private static Charset sniff(Path file) throws IOException {
        try (InputStream in = Files.newInputStream(file)) {
            byte[] buf = new byte[1 << 16];
            int n = in.readNBytes(buf, 0, 4);
            if (n >= 3 && (buf[0] & 0xFF) == 0xEF && (buf[1] & 0xFF) == 0xBB && (buf[2] & 0xFF) == 0xBF) return StandardCharsets.UTF_8;
            if (n >= 2 && (((buf[0] & 0xFF) == 0xFE && (buf[1] & 0xFF) == 0xFF) || ((buf[0] & 0xFF) == 0xFF && (buf[1] & 0xFF) == 0xFE)))
                return StandardCharsets.UTF_16;
            // validate UTF-8 over the whole file; ASCII bytes take the fast path
            int pending = 0;       // continuation bytes still expected
            int off = 0, len = n;
            while (true) {
                for (int i = off; i < len; i++) {
                    int b = buf[i];
                    if (pending > 0) {
                        if ((b & 0xC0) != 0x80) return WINDOWS_1252;
                        pending--;
                    } else if (b >= 0) {
                        // ASCII
                    } else if ((b & 0xE0) == 0xC0) {
                        if ((b & 0xFF) < 0xC2) return WINDOWS_1252;
                        pending = 1;
                    } else if ((b & 0xF0) == 0xE0) pending = 2;
                    else if ((b & 0xF8) == 0xF0 && (b & 0xFF) <= 0xF4) pending = 3;
                    else return WINDOWS_1252;
                }
                len = in.read(buf, 0, buf.length);
                if (len < 0) break;
                off = 0;
            }
            return pending == 0 ? StandardCharsets.UTF_8 : WINDOWS_1252;
        }
    }

    private static final Charset WINDOWS_1252 = Charset.forName("windows-1252");

    static IOException decodeError(String file, Charset cs, long line, CharacterCodingException e) {
        return new IOException("Cannot read " + file + " as " + cs.name() + ": invalid byte sequence at or after line " + line
                + ". Set the feed encoding to 'auto' or to the file's encoding (e.g. windows-1252 or ISO-8859-1).", e);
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
        private final String fileName;
        private final Charset cs;
        private long line = -1, prevEnd = 0;
        private int fields = -1;

        CsvReader(Path file, String fileName, String delimiter, Charset cs) throws IOException {
            this.fileName = fileName;
            this.cs = cs;
            Reader r = Files.newBufferedReader(file, cs);
            CSVFormat fmt = CSVFormat.DEFAULT.builder()
                    .setDelimiter(delimiter)
                    .setIgnoreEmptyLines(true)
                    .setIgnoreSurroundingSpaces(false)
                    .get();
            try {
                parser = CSVParser.builder().setReader(r).setFormat(fmt).get();
            } catch (CharacterCodingException e) {
                r.close();
                throw decodeError(fileName, cs, 1, e);
            }
            it = parser.iterator();
            CSVRecord h = nextRecord();
            if (h != null) for (String x : h) headers.add(clean(x));
        }

        private CSVRecord nextRecord() throws IOException {
            try {
                if (!it.hasNext()) return null;
                CSVRecord rec = it.next();
                // the record starts on the line after the previous record ended (blank lines are skipped, rarely)
                line = prevEnd + 1;
                prevEnd = parser.getCurrentLineNumber();
                return rec;
            } catch (UncheckedIOException e) {
                if (e.getCause() instanceof CharacterCodingException c) throw decodeError(fileName, cs, parser.getCurrentLineNumber() + 1, c);
                throw e.getCause();
            } catch (IllegalStateException e) {
                if (e.getCause() instanceof CharacterCodingException c) throw decodeError(fileName, cs, parser.getCurrentLineNumber() + 1, c);
                throw new IOException(fileName + " line " + (parser.getCurrentLineNumber() + 1) + ": " + e.getMessage(), e);
            }
        }

        public List<String> headers() { return headers; }

        public String[] next() throws IOException {
            CSVRecord rec = nextRecord();
            if (rec == null) return null;
            fields = rec.size();
            String[] row = new String[headers.size()];
            for (int i = 0; i < row.length; i++) row[i] = i < fields ? rec.get(i) : "";
            return row;
        }

        public long lineNumber() { return line; }
        public int lastFieldCount() { return fields; }
        public String charset() { return cs.name(); }

        public void close() throws IOException { parser.close(); }
    }

    // ------------------------------------------------------------------ Excel (max ~1M rows per sheet by Excel's own limit)
    static final class ExcelReader implements RowReader {
        private final Workbook wb;
        private final Iterator<Row> rows;
        private final List<String> headers = new ArrayList<>();
        private final DataFormatter fmt = new DataFormatter(Locale.ROOT);
        private final FormulaEvaluator eval;

        /** Per column: decimal separator a typed number is written with, so the column's number format reads it back. */
        private char[] decimalSep = new char[0];
        private final FeedConfig cfg;

        ExcelReader(Path file, String sheetName) throws IOException { this(file, sheetName, null); }

        /**
         * Typed numeric cells are numbers, whatever the feed's text format: they are written as plain digits with the
         * decimal separator of the column's number format (e.g. 101,25 when the feed reads decimal commas), so a
         * European CSV and an Excel file of the same data compare equal and nothing becomes unparseable.
         */
        ExcelReader(Path file, String sheetName, FeedConfig cfg) throws IOException {
            this.cfg = cfg;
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
                    decimalSep = new char[headers.size()];
                    for (int i = 0; i < headers.size(); i++) decimalSep[i] = decimalFor(headers.get(i));
                    break;
                }
            }
        }

        private char decimalFor(String column) {
            if (cfg == null) return '.';
            ColumnRule r = cfg.columns == null ? null : cfg.columns.get(column);
            String d = r != null && r.decimalSeparator != null ? r.decimalSeparator : cfg.decimalSeparator;
            return d != null && d.trim().equals(",") ? ',' : '.';
        }

        private List<String> cells(Row r, int n) {
            List<String> out = new ArrayList<>(Math.max(n, 0));
            for (int i = 0; i < n; i++) {
                String v = value(r.getCell(i));
                if (i < decimalSep.length && decimalSep[i] == ',' && r.getCell(i) != null && typedNumber(r.getCell(i))) v = v.replace('.', ',');
                out.add(v);
            }
            return out;
        }

        private boolean typedNumber(Cell c) {
            CellType t = c.getCellType() == CellType.FORMULA ? c.getCachedFormulaResultType() : c.getCellType();
            return t == CellType.NUMERIC && !DateUtil.isCellDateFormatted(c);
        }

        private String value(Cell c) {
            if (c == null) return "";
            CellType t = c.getCellType() == CellType.FORMULA ? eval.evaluateFormulaCell(c) : c.getCellType();
            if (t == CellType.NUMERIC) {
                if (DateUtil.isCellDateFormatted(c)) {
                    // typed, locale-independent: ISO date, or ISO date-time when there is a time part
                    java.time.LocalDateTime dt = c.getLocalDateTimeCellValue();
                    if (dt == null) return "";
                    return dt.toLocalTime().equals(java.time.LocalTime.MIDNIGHT) ? dt.toLocalDate().toString()
                            : java.time.format.DateTimeFormatter.ISO_LOCAL_DATE_TIME.format(dt);
                }
                // raw value, not the displayed (possibly rounded) format
                return CellComparer.plain(BigDecimal.valueOf(c.getNumericCellValue()));
            }
            if (t == CellType.BOOLEAN) return String.valueOf(c.getBooleanCellValue());
            if (t == CellType.STRING) return c.getRichStringCellValue().getString();
            if (t == CellType.ERROR) return "#ERR";
            return "";
        }

        private long line = -1;

        public List<String> headers() { return headers; }
        public long lineNumber() { return line; }

        public String[] next() {
            while (rows.hasNext()) {
                Row r = rows.next();
                line = r.getRowNum() + 1L;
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
