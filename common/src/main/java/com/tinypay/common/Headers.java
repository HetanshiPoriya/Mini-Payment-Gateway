package com.tinypay.common;

/** Headers the gateway sets for the services behind it. Copies sent by clients are stripped. */
public final class Headers {

    public static final String REQUEST_ID = "X-Request-Id";
    public static final String MERCHANT_ID = "X-Merchant-Id";
    public static final String ROLE = "X-Role";
    public static final String CLIENT_IP = "X-Client-Ip";
    public static final String INTERNAL_TOKEN = "X-Internal-Token";
    public static final String IDEMPOTENCY_KEY = "Idempotency-Key";

    private Headers() {}
}
