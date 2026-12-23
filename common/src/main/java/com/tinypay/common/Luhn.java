package com.tinypay.common;

/** The checksum every card number carries. */
public final class Luhn {

    private Luhn() {}

    public static boolean valid(String pan) {
        int sum = 0;
        boolean dbl = false;
        for (int i = pan.length() - 1; i >= 0; i--) {
            int d = pan.charAt(i) - '0';
            if (d < 0 || d > 9) {
                return false;
            }
            if (dbl) {
                d *= 2;
                if (d > 9) {
                    d -= 9;
                }
            }
            sum += d;
            dbl = !dbl;
        }
        return !pan.isEmpty() && sum % 10 == 0;
    }
}
