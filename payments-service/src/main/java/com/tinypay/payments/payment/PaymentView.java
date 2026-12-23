package com.tinypay.payments.payment;

/** The payment as merchants see it in the API, in webhooks and in internal events. */
public record PaymentView(String id, String orderId, long amount, String currency, PaymentStatus status, Method method,
                          Card card, String vpa, Long fee, Long gst, long amountRefunded, String errorCode,
                          String errorMessage, long createdAt, Long capturedAt) {

    public record Card(String last4, String network) {}

    public static PaymentView of(Payment p) {
        return new PaymentView(p.getId(), p.getOrderId(), p.getAmount(), p.getCurrency(), p.getStatus(), p.getMethod(),
                p.getMethod() == Method.CARD ? new Card(p.getCardLast4(), p.getCardNetwork()) : null, p.getVpa(),
                p.getFee(), p.getGst(), p.getAmountRefunded(), p.getErrorCode(), p.getErrorMessage(),
                p.getCreatedAt().getEpochSecond(),
                p.getCapturedAt() == null ? null : p.getCapturedAt().getEpochSecond());
    }
}
