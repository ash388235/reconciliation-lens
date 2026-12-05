package com.recon.engine;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;
import java.time.format.DateTimeParseException;
import java.time.format.ResolverStyle;
import java.time.temporal.TemporalAccessor;
import java.util.*;

/**
 * How the values of one column on one side are read: value map, then type-specific parsing
 * (number format and null tokens, date formats, boolean tokens). Immutable and thread-safe.
 *
 * {@link #parse} returns a typed value (BigDecimal, Long epoch-day, LocalDateTime, Boolean, or the mapped String for
 * TEXT), {@link #NULL} for blank / null tokens, or {@link #ERROR} for a value that does not parse.
 */
final class ColumnSpec {
    static final Object NULL = new Object() { public String toString() { return "NULL"; } };
    static final Object ERROR = new Object() { public String toString() { return "ERROR"; } };

    private static final List<String> DEFAULT_TRUE = List.of("Y", "YES", "TRUE", "T", "1");
    private static final List<String> DEFAULT_FALSE = List.of("N", "NO", "FALSE", "F", "0");
    private static final DateTimeFormatter[] DEFAULT_DATE = formatters(List.of("yyyy-MM-dd", "yyyyMMdd", "yyyy/MM/dd", "dd-MMM-yyyy"));
    private static final DateTimeFormatter ISO_DT = DateTimeFormatter.ISO_LOCAL_DATE_TIME;

    final ColumnRule.Type type;
    final boolean caseInsensitive;
    private final Map<String, String> sideMap, commonMap;
    // numbers
    final char dec, thou;                 // thou == 0: no thousands separator
    final boolean paren, percent;
    private final String[] nullTokens;
    // dates
    private final DateTimeFormatter[] dateFmts;     // null = ISO defaults
    private final List<String> datePatterns;
    private volatile int lastFmt;                   // hint: index of the format that matched last
    // booleans
    private final Set<String> trues, falses;

    private ColumnSpec(ColumnRule.Type type, boolean ci, Map<String, String> sideMap, Map<String, String> commonMap,
                       char dec, char thou, boolean paren, boolean percent, List<String> nullTokens,
                       List<String> datePatterns, List<String> trues, List<String> falses) {
        this.type = type;
        this.caseInsensitive = ci;
        this.sideMap = normMap(sideMap, ci);
        this.commonMap = normMap(commonMap, ci);
        this.dec = dec;
        this.thou = thou;
        this.paren = paren;
        this.percent = percent;
        this.nullTokens = nullTokens == null ? new String[0]
                : nullTokens.stream().filter(Objects::nonNull).map(String::trim).filter(s -> !s.isEmpty()).toArray(String[]::new);
        this.datePatterns = datePatterns == null || datePatterns.isEmpty() ? null : List.copyOf(datePatterns);
        this.dateFmts = this.datePatterns == null ? null : formatters(this.datePatterns);
        this.trues = upper(trues == null || trues.isEmpty() ? DEFAULT_TRUE : trues);
        this.falses = upper(falses == null || falses.isEmpty() ? DEFAULT_FALSE : falses);
    }

    /** The spec for side A (baseline) or B (test run) of a column. */
    static ColumnSpec of(FeedConfig f, ColumnRule r, boolean sideA) {
        char dec = decimal(r.decimalSeparator != null ? r.decimalSeparator : f.decimalSeparator);
        char thou = thousands(r.thousandsSeparator != null ? r.thousandsSeparator : f.thousandsSeparator, dec);
        List<String> fmts = sideA ? r.dateFormatsA : r.dateFormatsB;
        if (fmts == null || fmts.isEmpty()) fmts = r.dateFormats;
        if (fmts == null || fmts.isEmpty()) fmts = f.dateFormats;
        return new ColumnSpec(r.type, r.caseInsensitive, sideA ? r.valueMapA : r.valueMapB, r.valueMap, dec, thou,
                r.parenthesesNegative != null ? r.parenthesesNegative : f.parenthesesNegative,
                r.allowPercent != null ? r.allowPercent : f.allowPercent,
                r.nullTokens != null ? r.nullTokens : f.nullTokens, fmts, r.trueTokens, r.falseTokens);
    }

    /** Reads the canonical form written by {@link #canonical(Object)} (used for consolidated rows). */
    static ColumnSpec canonical(FeedConfig f, ColumnRule r) {
        return new ColumnSpec(r.type, r.caseInsensitive, null, null, '.', (char) 0, false, false,
                r.nullTokens != null ? r.nullTokens : f.nullTokens, null, null, null);
    }

    boolean hasMaps() { return sideMap != null || commonMap != null; }

    /** True when the number format differs from the plain "1234.5 / 1,234.5" form (so display values get normalised). */
    boolean nonDefaultNumberFormat() {
        return type == ColumnRule.Type.NUMERIC && (dec != '.' || (thou != ',' && thou != 0) || hasMaps());
    }

    /** True when both specs read every input identically (no side-specific map or format). */
    boolean sameReading(ColumnSpec o) {
        return Objects.equals(sideMap, o.sideMap) && Objects.equals(commonMap, o.commonMap) && dec == o.dec && thou == o.thou
                && paren == o.paren && percent == o.percent && Arrays.equals(nullTokens, o.nullTokens)
                && Objects.equals(datePatterns, o.datePatterns) && trues.equals(o.trues) && falses.equals(o.falses);
    }

    // ------------------------------------------------------------------ value maps
    /** Applies the side map, then the common map, to the trimmed value. Returns the input when nothing maps. */
    String map(String raw) {
        if (raw == null || (sideMap == null && commonMap == null)) return raw;
        String k = raw.trim();
        if (caseInsensitive) k = k.toUpperCase(Locale.ROOT);
        String v = raw;
        if (sideMap != null) {
            String m = sideMap.get(k);
            if (m != null) { v = m; k = caseInsensitive ? m.trim().toUpperCase(Locale.ROOT) : m.trim(); }
        }
        if (commonMap != null) {
            String m = commonMap.get(k);
            if (m != null) v = m;
        }
        return v;
    }

    // ------------------------------------------------------------------ parsing
    Object parse(String raw) {
        if (raw == null) return type == ColumnRule.Type.TEXT ? "" : NULL;
        String s = map(raw);
        switch (type) {
            case NUMERIC: return number(s);
            case DATE: return date(s);
            case DATETIME: return dateTime(s);
            case BOOLEAN: return bool(s);
            default: return s;
        }
    }

    boolean isNullToken(String s, int st, int en) {
        int len = en - st;
        for (String t : nullTokens)
            if (t.length() == len && s.regionMatches(true, st, t, 0, len)) return true;
        return false;
    }

    private static boolean ws(char c) { return c <= ' ' || c == ' ' || c == ' '; }

    Object number(String s) {
        int st = 0, en = s.length();
        while (st < en && ws(s.charAt(st))) st++;
        while (en > st && ws(s.charAt(en - 1))) en--;
        if (st == en) return NULL;
        BigDecimal v = parseNumber(s, st, en);
        if (v != null) return v;
        return isNullToken(s, st, en) ? NULL : ERROR;
    }

    /** Fast path for the common plain form [-]digits[dec digits] with up to 18 digits; null otherwise. */
    private BigDecimal plainDecimal(String s, int st, int en) {
        int i = st;
        boolean neg = false;
        if (i < en && s.charAt(i) == '-') { neg = true; i++; }
        if (i >= en || en - i > 19) return null;
        long v = 0;
        int digits = 0, scale = -1;
        for (; i < en; i++) {
            char c = s.charAt(i);
            if (c >= '0' && c <= '9') {
                v = v * 10 + (c - '0');
                digits++;
                if (scale >= 0) scale++;
            } else if (c == dec && scale < 0) {
                scale = 0;
            } else {
                return null;
            }
        }
        if (digits == 0 || digits > 18 || scale == 0) return null;   // "5." and friends: general path decides
        return BigDecimal.valueOf(neg ? -v : v, Math.max(0, scale));
    }

    /** Strict parse of s[st,en) under this spec, or null. Thousands groups must have exactly 3 digits. */
    BigDecimal parseNumber(String s, int st, int en) {
        BigDecimal fast = plainDecimal(s, st, en);
        if (fast != null) return fast;
        boolean neg = false;
        if (paren && en - st > 2 && s.charAt(st) == '(' && s.charAt(en - 1) == ')') {
            neg = true;
            st++; en--;
            while (st < en && ws(s.charAt(st))) st++;
            while (en > st && ws(s.charAt(en - 1))) en--;
        }
        if (percent && en > st && s.charAt(en - 1) == '%') {
            en--;
            while (en > st && ws(s.charAt(en - 1))) en--;
        }
        if (st >= en) return null;
        char[] buf = new char[en - st + 1];
        int n = 0;
        char c0 = s.charAt(st);
        if (c0 == '+' || c0 == '-') {
            if (neg) return null;
            if (c0 == '-') buf[n++] = '-';
            st++;
        }
        int intDigits = 0, sinceSep = -1, digits = 0;
        boolean seenDec = false, seenExp = false, expDigit = false;
        for (int i = st; i < en; i++) {
            char c = s.charAt(i);
            if (c >= '0' && c <= '9') {
                buf[n++] = c;
                if (seenExp) expDigit = true;
                else {
                    digits++;
                    if (!seenDec) {
                        intDigits++;
                        if (sinceSep >= 0 && ++sinceSep > 3) return null;
                    }
                }
            } else if (c == dec && !seenDec && !seenExp) {
                if (sinceSep >= 0 && sinceSep != 3) return null;
                buf[n++] = '.';
                seenDec = true;
            } else if (thou != 0 && !seenDec && !seenExp && (c == thou || (thou == ' ' && (c == ' ' || c == ' ')))) {
                if (intDigits == 0) return null;
                if (sinceSep < 0 ? intDigits > 3 : sinceSep != 3) return null;
                sinceSep = 0;
            } else if ((c == 'e' || c == 'E') && !seenExp && digits > 0) {
                if (!seenDec && sinceSep >= 0 && sinceSep != 3) return null;
                buf[n++] = 'E';
                seenExp = true;
                if (i + 1 < en && (s.charAt(i + 1) == '+' || s.charAt(i + 1) == '-')) buf[n++] = s.charAt(++i);
            } else {
                return null;
            }
        }
        if (digits == 0 || (seenExp && !expDigit)) return null;
        if (!seenDec && !seenExp && sinceSep >= 0 && sinceSep != 3) return null;
        try {
            BigDecimal v = new BigDecimal(buf, 0, n);
            return neg ? v.negate() : v;
        } catch (NumberFormatException | ArithmeticException e) {
            return null;
        }
    }

    private Object date(String s) {
        String t = s.trim();
        if (t.isEmpty() || isNullToken(t, 0, t.length())) return NULL;
        if (dateFmts == null) {
            // ISO defaults; also accept an ISO date-time and keep the date part
            if (t.length() > 10 && (t.charAt(10) == 'T' || t.charAt(10) == ' ') && t.charAt(4) == '-') t = t.substring(0, 10);
            TemporalAccessor a = tryFormats(t, DEFAULT_DATE);
            return a == null ? ERROR : (Object) LocalDate.from(a).toEpochDay();
        }
        TemporalAccessor a = tryFormats(t, dateFmts);
        if (a == null) return ERROR;
        try {
            return LocalDate.from(a).toEpochDay();
        } catch (RuntimeException e) {
            return ERROR;
        }
    }

    private Object dateTime(String s) {
        String t = s.trim();
        if (t.isEmpty() || isNullToken(t, 0, t.length())) return NULL;
        if (dateFmts == null) {
            if (t.length() > 10 && t.charAt(10) == ' ') t = t.substring(0, 10) + 'T' + t.substring(11).trim();
            try {
                if (t.length() <= 10) return LocalDate.parse(t).atStartOfDay();
                char last = t.charAt(t.length() - 1);
                boolean offset = last == 'Z' || t.lastIndexOf('+') > 10 || t.lastIndexOf('-') > 10;
                if (offset) return OffsetDateTime.parse(t).withOffsetSameInstant(ZoneOffset.UTC).toLocalDateTime();
                return LocalDateTime.parse(t, ISO_DT);
            } catch (DateTimeParseException e) {
                TemporalAccessor a = tryFormats(t, DEFAULT_DATE);
                return a == null ? ERROR : LocalDate.from(a).atStartOfDay();
            }
        }
        TemporalAccessor a = tryFormats(t, dateFmts);
        if (a == null) return ERROR;
        try {
            if (a.isSupported(java.time.temporal.ChronoField.OFFSET_SECONDS))
                return OffsetDateTime.from(a).withOffsetSameInstant(ZoneOffset.UTC).toLocalDateTime();
            if (a.isSupported(java.time.temporal.ChronoField.HOUR_OF_DAY)) return LocalDateTime.from(a);
            return LocalDate.from(a).atStartOfDay();
        } catch (RuntimeException e) {
            return ERROR;
        }
    }

    private TemporalAccessor tryFormats(String t, DateTimeFormatter[] fmts) {
        int hint = lastFmt;
        if (hint < fmts.length) {
            TemporalAccessor a = tryOne(t, fmts[hint]);
            if (a != null) return a;
        }
        for (int i = 0; i < fmts.length; i++) {
            if (i == hint) continue;
            TemporalAccessor a = tryOne(t, fmts[i]);
            if (a != null) { lastFmt = i; return a; }
        }
        return null;
    }

    private static TemporalAccessor tryOne(String t, DateTimeFormatter f) {
        try {
            return f.parse(t);
        } catch (DateTimeParseException e) {
            return null;
        }
    }

    private Object bool(String s) {
        String t = s.trim();
        if (t.isEmpty()) return NULL;
        String u = t.toUpperCase(Locale.ROOT);
        if (trues.contains(u)) return Boolean.TRUE;
        if (falses.contains(u)) return Boolean.FALSE;
        return isNullToken(t, 0, t.length()) ? NULL : ERROR;
    }

    /** Canonical text of a parsed value (readable by {@link #canonical(FeedConfig, ColumnRule)}). */
    static String canonical(Object v) {
        if (v == null || v == NULL) return "";
        if (v instanceof BigDecimal d) return BigDecimalUtil.plain(d);
        if (v instanceof Long day) return LocalDate.ofEpochDay(day).toString();
        if (v instanceof LocalDateTime dt) return ISO_DT.format(dt);
        return v.toString();
    }

    // ------------------------------------------------------------------ helpers
    static char decimal(String d) {
        if (d == null || d.isEmpty() || d.equals(".")) return '.';
        if (d.equals(",")) return ',';
        throw new IllegalArgumentException("Decimal separator must be '.' or ',' (got '" + d + "')");
    }

    static char thousands(String t, char dec) {
        char c;
        if (t == null || t.equalsIgnoreCase("auto")) c = dec == '.' ? ',' : '.';
        else if (t.isEmpty() || t.equalsIgnoreCase("none")) return 0;
        else if (t.equalsIgnoreCase("space") || t.equals(" ") || t.isBlank()) c = ' ';
        else if (t.equalsIgnoreCase("apostrophe") || t.equals("'") || t.equals("’")) c = '\'';
        else if (t.equals(",") || t.equals(".")) c = t.charAt(0);
        else throw new IllegalArgumentException("Thousands separator must be ',', '.', ' ', \"'\" or none (got '" + t + "')");
        if (c == dec) throw new IllegalArgumentException("Thousands separator and decimal separator are both '" + dec + "'");
        return c;
    }

    private static Map<String, String> normMap(Map<String, String> m, boolean ci) {
        if (m == null || m.isEmpty()) return null;
        Map<String, String> out = new HashMap<>();
        m.forEach((k, v) -> {
            if (k == null) return;
            String kk = k.trim();
            out.put(ci ? kk.toUpperCase(Locale.ROOT) : kk, v == null ? "" : v);
        });
        return out;
    }

    private static Set<String> upper(List<String> l) {
        Set<String> s = new HashSet<>();
        for (String x : l) if (x != null && !x.isBlank()) s.add(x.trim().toUpperCase(Locale.ROOT));
        return s;
    }

    static DateTimeFormatter[] formatters(List<String> patterns) {
        DateTimeFormatter[] out = new DateTimeFormatter[patterns.size()];
        for (int i = 0; i < out.length; i++) {
            String p = patterns.get(i);
            try {
                out[i] = new DateTimeFormatterBuilder().parseCaseInsensitive().appendPattern(strictYear(p))
                        .toFormatter(Locale.ENGLISH).withResolverStyle(ResolverStyle.STRICT);
            } catch (IllegalArgumentException e) {
                throw new IllegalArgumentException("Bad date format '" + p + "': " + e.getMessage());
            }
        }
        return out;
    }

    /** "yyyy" (year-of-era) needs an era under STRICT resolving; use "uuuu" (proleptic year) instead. */
    private static String strictYear(String p) {
        StringBuilder sb = new StringBuilder(p.length());
        boolean quoted = false;
        for (char c : p.toCharArray()) {
            if (c == '\'') quoted = !quoted;
            sb.append(!quoted && c == 'y' ? 'u' : c);
        }
        return sb.toString();
    }

    String describeFormat() {
        StringBuilder sb = new StringBuilder();
        if (type == ColumnRule.Type.NUMERIC) {
            if (dec != '.' || thou != ',') {
                sb.append(", decimal '").append(dec).append("'");
                sb.append(thou == 0 ? ", no thousands sep" : ", thousands '" + thou + "'");
            }
        } else if ((type == ColumnRule.Type.DATE || type == ColumnRule.Type.DATETIME) && datePatterns != null) {
            sb.append(", formats ").append(String.join(" | ", datePatterns));
        }
        return sb.toString();
    }

    int mapSize() {
        return (sideMap == null ? 0 : sideMap.size()) + (commonMap == null ? 0 : commonMap.size());
    }
}
