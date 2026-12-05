package com.recon.engine;

import java.math.BigDecimal;

final class BigDecimalUtil {
    private BigDecimalUtil() {}

    /** Lenient numeric parse: "1,234.50", "(12.5)" = -12.5, "5%", blanks -> null, junk -> null. */
    static BigDecimal parse(String s) {
        if (s == null) return null;
        s = s.trim();
        if (s.isEmpty()) return null;
        boolean neg = false;
        if (s.length() > 2 && s.charAt(0) == '(' && s.charAt(s.length() - 1) == ')') {
            neg = true;
            s = s.substring(1, s.length() - 1).trim();
        }
        if (s.indexOf(',') >= 0) s = s.replace(",", "");
        if (s.endsWith("%")) s = s.substring(0, s.length() - 1);
        if (s.startsWith("+")) s = s.substring(1);
        try {
            BigDecimal v = new BigDecimal(s);
            return neg ? v.negate() : v;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    static String plain(double d) {
        return BigDecimal.valueOf(d).stripTrailingZeros().toPlainString();
    }

    static String plain(BigDecimal d) {
        if (d == null) return null;
        String s = d.stripTrailingZeros().toPlainString();
        return s.equals("-0") ? "0" : s;
    }
}
