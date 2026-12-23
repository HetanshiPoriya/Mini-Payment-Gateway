package com.tinypay.payments.order;

import java.util.Map;

public record OrderView(String id, long amount, long amountPaid, String currency, OrderStatus status, String receipt,
                        Map<String, String> notes, CaptureMode captureMode, String callbackUrl, int attempts,
                        long createdAt, long expiresAt) {

    public static OrderView of(Order o) {
        return new OrderView(o.getId(), o.getAmount(), o.getAmountPaid(), o.getCurrency(), o.getStatus(),
                o.getReceipt(), o.getNotes(), o.getCaptureMode(), o.getCallbackUrl(), o.getAttempts(),
                o.getCreatedAt().getEpochSecond(), o.getExpiresAt().getEpochSecond());
    }
}
