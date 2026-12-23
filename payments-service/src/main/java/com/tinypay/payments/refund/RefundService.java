package com.tinypay.payments.refund;

import com.tinypay.common.events.Outbox;
import com.tinypay.common.events.Topics;
import com.tinypay.common.web.ApiException;
import com.tinypay.payments.PaymentsProperties;
import com.tinypay.payments.payment.Payment;
import com.tinypay.payments.payment.PaymentRepository;
import com.tinypay.payments.payment.PaymentStatus;
import com.tinypay.payments.payment.PaymentTransitions;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Refund state changes. The payment row is locked first, every time: that is what stops two refunds
 * from both seeing the full amount as available.
 */
@Service
public class RefundService {

    private final PaymentRepository payments;
    private final RefundRepository refunds;
    private final PaymentTransitions transitions;
    private final Outbox outbox;
    private final PaymentsProperties properties;
    private final MeterRegistry metrics;

    public RefundService(PaymentRepository payments, RefundRepository refunds, PaymentTransitions transitions,
            Outbox outbox, PaymentsProperties properties, MeterRegistry metrics) {
        this.payments = payments;
        this.refunds = refunds;
        this.transitions = transitions;
        this.outbox = outbox;
        this.properties = properties;
        this.metrics = metrics;
    }

    /** Reserves the amount now. The bank is called after commit, by {@link RefundProcessor}. */
    @Transactional
    public RefundView create(UUID merchantId, String paymentId, Long amount, String reason) {
        Payment p = payments.lock(paymentId).filter(found -> found.getMerchantId().equals(merchantId))
                .orElseThrow(() -> ApiException.notFound("payment"));
        if (p.getStatus() != PaymentStatus.CAPTURED && p.getStatus() != PaymentStatus.PARTIALLY_REFUNDED) {
            throw ApiException.conflict("invalid_state", "Payment is " + p.getStatus() + " and cannot be refunded");
        }
        long value = amount == null ? p.refundable() : amount;
        p.reserveRefund(value);
        Refund r = refunds.saveAndFlush(Refund.create(p, value, reason, firstInquiry()));
        publish(Topics.REFUND_CREATED, r);
        count(r);
        return RefundView.of(r);
    }

    /** Marks the refund as sent. Returns null when it already has a final result. */
    @Transactional
    public Refund markSent(String id) {
        Refund r = lock(id);
        if (!r.open()) {
            return null;
        }
        r.setStatus(RefundStatus.PENDING);
        r.setNextInquiryAt(firstInquiry());
        return r;
    }

    @Transactional
    public void processed(String id) {
        Refund r = lock(id);
        if (!r.open()) {
            return;
        }
        r.setStatus(RefundStatus.PROCESSED);
        r.setProcessedAt(Instant.now());
        r.setNextInquiryAt(null);
        refunds.saveAndFlush(r);
        transitions.refunded(r.getPaymentId(), refunds.totalProcessed(r.getPaymentId()));
        publish(Topics.REFUND_PROCESSED, r);
        count(r);
    }

    /** The bank said no: the reserved amount becomes refundable again. */
    @Transactional
    public void failed(String id, String errorCode) {
        Refund r = lock(id);
        if (!r.open()) {
            return;
        }
        r.setStatus(RefundStatus.FAILED);
        r.setErrorCode(errorCode);
        r.setNextInquiryAt(null);
        payments.lock(r.getPaymentId()).orElseThrow().releaseRefund(r.getAmount());
        publish(Topics.REFUND_FAILED, r);
        count(r);
    }

    @Transactional
    public void postpone(String id) {
        Refund r = lock(id);
        if (r.open()) {
            r.setInquiryAttempts(r.getInquiryAttempts() + 1);
            r.setNextInquiryAt(Instant.now().plus(properties.inquiry().delay(r.getInquiryAttempts())));
        }
    }

    private Refund lock(String id) {
        refunds.paymentIdOf(id).flatMap(payments::lock).orElseThrow(() -> ApiException.notFound("refund"));
        return refunds.lock(id).orElseThrow();
    }

    private Instant firstInquiry() {
        return Instant.now().plus(properties.bank().timeout()).plusSeconds(5);
    }

    private void publish(String topic, Refund r) {
        outbox.save(topic, r.getId(), r.getMerchantId(), Map.of("refund", RefundView.of(r)));
    }

    private void count(Refund r) {
        metrics.counter("refunds_total", "status", r.getStatus().name()).increment();
    }
}
