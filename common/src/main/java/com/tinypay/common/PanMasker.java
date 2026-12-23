package com.tinypay.common;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Replaces anything that looks like a card number (13-19 digits passing Luhn) with a masked form. */
public final class PanMasker {

    private static final Pattern CANDIDATE = Pattern.compile("(?<!\\d)\\d(?:[ -]?\\d){12,18}(?!\\d)");

    private PanMasker() {}

    public static String mask(String text) {
        if (text == null || text.length() < 13) {
            return text;
        }
        Matcher m = CANDIDATE.matcher(text);
        StringBuilder out = null;
        while (m.find()) {
            String digits = m.group().replaceAll("[ -]", "");
            if (Luhn.valid(digits)) {
                if (out == null) {
                    out = new StringBuilder();
                }
                m.appendReplacement(out, "************" + digits.substring(digits.length() - 4));
            }
        }
        return out == null ? text : m.appendTail(out).toString();
    }
}
