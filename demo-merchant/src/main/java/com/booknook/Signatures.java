package com.booknook;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.HexFormat;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/** What every merchant has to check before believing a redirect or a webhook. */
public final class Signatures {

    private static final long MAX_AGE_SECONDS = 300;

    private Signatures() {}

    public static boolean redirectIsGenuine(String secret, String orderId, String paymentId, String signature) {
        return matches(secret, orderId + "|" + paymentId, signature);
    }

    /** The timestamp is part of what is signed, so an old webhook cannot be replayed later. */
    public static boolean webhookIsGenuine(String secret, String timestamp, String rawBody, String signature,
            Instant now) {
        try {
            if (Math.abs(now.getEpochSecond() - Long.parseLong(timestamp)) > MAX_AGE_SECONDS) {
                return false;
            }
        } catch (NumberFormatException e) {
            return false;
        }
        return matches(secret, timestamp + "." + rawBody, signature);
    }

    private static boolean matches(String secret, String payload, String signature) {
        return signature != null && MessageDigest.isEqual(hmac(secret, payload).getBytes(StandardCharsets.UTF_8),
                signature.getBytes(StandardCharsets.UTF_8));
    }

    static String hmac(String secret, String payload) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal(payload.getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }
}
