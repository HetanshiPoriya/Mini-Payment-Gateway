package com.tinypay.payments.payment;

import java.util.Map;
import java.util.Set;

public enum PaymentStatus {
    CREATED, PENDING, AUTHORIZED, CAPTURED, PARTIALLY_REFUNDED, REFUNDED, FAILED, VOIDED;

    private static final Map<PaymentStatus, Set<PaymentStatus>> NEXT = Map.of(
            CREATED, Set.of(PENDING, AUTHORIZED, CAPTURED, FAILED),
            PENDING, Set.of(AUTHORIZED, CAPTURED, FAILED),
            AUTHORIZED, Set.of(CAPTURED, VOIDED),
            CAPTURED, Set.of(PARTIALLY_REFUNDED, REFUNDED),
            PARTIALLY_REFUNDED, Set.of(PARTIALLY_REFUNDED, REFUNDED));

    public boolean canMoveTo(PaymentStatus next) {
        return NEXT.getOrDefault(this, Set.of()).contains(next);
    }

    public boolean isFinal() {
        return this == FAILED || this == VOIDED || this == REFUNDED;
    }

    /** The money was taken, whether or not some of it has been refunded since. */
    public boolean isPaid() {
        return this == CAPTURED || this == PARTIALLY_REFUNDED || this == REFUNDED;
    }
}
