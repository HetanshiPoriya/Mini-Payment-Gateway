package com.tinypay.common;

import java.security.SecureRandom;

/** Prefixed, unguessable identifiers such as {@code order_Np3kX9aQ2LmZ8r}. */
public final class Ids {

    private static final SecureRandom RANDOM = new SecureRandom();
    private static final String BASE62 = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz";

    private Ids() {}

    public static String of(String prefix) {
        return prefix + "_" + base62(14);
    }

    public static String base62(int length) {
        StringBuilder sb = new StringBuilder(length);
        for (int i = 0; i < length; i++) {
            sb.append(BASE62.charAt(RANDOM.nextInt(BASE62.length())));
        }
        return sb.toString();
    }

    /** Upper-case letters and digits only, for references that bank systems must accept. */
    public static String upper(int length) {
        StringBuilder sb = new StringBuilder(length);
        for (int i = 0; i < length; i++) {
            sb.append(BASE62.charAt(RANDOM.nextInt(36)));
        }
        return sb.toString();
    }

    public static byte[] bytes(int length) {
        byte[] b = new byte[length];
        RANDOM.nextBytes(b);
        return b;
    }
}
