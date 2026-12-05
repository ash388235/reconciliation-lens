package com.recon.engine;

import java.math.BigDecimal;

final class BigDecimalUtil {
    private BigDecimalUtil() {}

    private static final ColumnSpec DEFAULT = ColumnSpec.of(new FeedConfig(), ColumnRule.of(ColumnRule.Type.NUMERIC), true);

    /**
     * Default-format parse: "1,234.50", "(12.5)" = -12.5, "5%", "1e3"; blanks, null tokens and junk -> null.
     * Thousands groups must have 3 digits, so "1,5" is not a number (never 15).
     */
    static BigDecimal parse(String s) {
        if (s == null) return null;
        Object v = DEFAULT.number(s);
        return v instanceof BigDecimal d ? d : null;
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
