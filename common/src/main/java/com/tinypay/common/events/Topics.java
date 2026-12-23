package com.tinypay.common.events;

import java.util.List;

public final class Topics {

    public static final String PAYMENT_AUTHORIZED = "payment.authorized";
    public static final String PAYMENT_CAPTURED = "payment.captured";
    public static final String PAYMENT_FAILED = "payment.failed";
    public static final String PAYMENT_VOIDED = "payment.voided";
    public static final String ORDER_PAID = "order.paid";
    public static final String REFUND_CREATED = "refund.created";
    public static final String REFUND_PROCESSED = "refund.processed";
    public static final String REFUND_FAILED = "refund.failed";
    public static final String SETTLEMENT_CREATED = "settlement.created";
    public static final String SETTLEMENT_PROCESSED = "settlement.processed";

    public static final List<String> ALL = List.of(PAYMENT_AUTHORIZED, PAYMENT_CAPTURED, PAYMENT_FAILED,
            PAYMENT_VOIDED, ORDER_PAID, REFUND_CREATED, REFUND_PROCESSED, REFUND_FAILED,
            SETTLEMENT_CREATED, SETTLEMENT_PROCESSED);

    /** Events merchants may subscribe to. */
    public static final List<String> WEBHOOK_EVENTS = List.of(PAYMENT_AUTHORIZED, PAYMENT_CAPTURED,
            PAYMENT_FAILED, PAYMENT_VOIDED, ORDER_PAID, REFUND_PROCESSED, REFUND_FAILED, SETTLEMENT_PROCESSED);

    private Topics() {}
}
