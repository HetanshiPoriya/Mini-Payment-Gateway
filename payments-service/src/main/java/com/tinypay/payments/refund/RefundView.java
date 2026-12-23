package com.tinypay.payments.refund;

public record RefundView(String id, String paymentId, long amount, RefundStatus status, String reason,
                         String errorCode, long createdAt, Long processedAt) {

    public static RefundView of(Refund r) {
        return new RefundView(r.getId(), r.getPaymentId(), r.getAmount(), r.getStatus(), r.getReason(),
                r.getErrorCode(), r.getCreatedAt().getEpochSecond(),
                r.getProcessedAt() == null ? null : r.getProcessedAt().getEpochSecond());
    }
}
