package com.tinypay.common;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Replaces anything that looks like a card number (13-19 digits passing Luhn) with a masked form. The
 * digits may be split into groups by single spaces or hyphens, and other numbers may stand right next to
 * them, as in "4111 1111 1111 1111 12/30".
 */
public final class PanMasker {

    private static final Pattern DIGITS = Pattern.compile("\\d+");
    private static final int MIN = 13;
    private static final int MAX = 19;

    private PanMasker() {}

    private record Group(int start, int end) {}

    public static String mask(String text) {
        if (text == null || text.length() < MIN) {
            return text;
        }
        List<Group> groups = new ArrayList<>();
        Matcher m = DIGITS.matcher(text);
        while (m.find()) {
            groups.add(new Group(m.start(), m.end()));
        }
        StringBuilder out = null;
        int copied = 0;
        for (int first = 0; first < groups.size(); first++) {
            int last = lastGroupOfCard(text, groups, first);
            if (last < 0) {
                continue;
            }
            if (out == null) {
                out = new StringBuilder();
            }
            int end = groups.get(last).end();
            String digits = digits(text, groups.get(first).start(), end);
            out.append(text, copied, groups.get(first).start())
                    .append("************").append(digits.substring(digits.length() - 4));
            copied = end;
            first = last;
        }
        return out == null ? text : out.append(text, copied, text.length()).toString();
    }

    /** The last group of the longest card number starting at this group, or -1 if none starts here. */
    private static int lastGroupOfCard(String text, List<Group> groups, int first) {
        int found = -1;
        int length = 0;
        for (int i = first; i < groups.size(); i++) {
            Group g = groups.get(i);
            if (i > first && !joined(text, groups.get(i - 1).end(), g.start())) {
                break;
            }
            length += g.end() - g.start();
            if (length > MAX) {
                break;
            }
            if (length >= MIN && Luhn.valid(digits(text, groups.get(first).start(), g.end()))) {
                found = i;
            }
        }
        return found;
    }

    private static boolean joined(String text, int end, int nextStart) {
        return nextStart - end == 1 && (text.charAt(end) == ' ' || text.charAt(end) == '-');
    }

    private static String digits(String text, int start, int end) {
        return text.substring(start, end).replace(" ", "").replace("-", "");
    }
}
