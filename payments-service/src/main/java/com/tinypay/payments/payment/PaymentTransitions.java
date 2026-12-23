package com.tinypay.payments.payment;

import com.tinypay.common.events.Outbox;
import com.tinypay.common.events.Topics;
import com.tinypay.common.web.ApiException;
import com.tinypay.payments.PaymentsProperties;
import com.tinypay.payments.fees.FeeCalculator;
import com.tinypay.payments.order.CaptureMode;
import com.tinypay.payments.order.Order;
import com.tinypay.payments.order.OrderRepository;
import com.tinypay.payments.order.OrderView;
import com.tinypay.payments.payment.Payment.Instrument;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * The only place a payment changes state. Each method is one short transaction that checks the
 * move, saves it, writes the audit row and queues the event. No bank call ever happens in here.
 *
 * <p>A checkout request, a bank callback, the inquiry job and reconciliation can all report the same
 * result. The first one applies it; the rest see it is already done and change nothing.
 *
 * <p>Locks are always taken order first, then payment.
 */
@Service
public class PaymentTransitions {

    private static final Logger log = LoggerFactory.getLogger(PaymentTransitions.class);
    private static final Set<PaymentStatus> IN_FLIGHT =
            Set.of(PaymentStatus.CREATED, PaymentStatus.PENDING, PaymentStatus.AUTHORIZED);

    private final OrderRepository orders;
    private final PaymentRepository payments;
    private final Outbox outbox;
    private final JdbcClient jdbc;
    private final PaymentsProperties properties;
    private final MeterRegistry metrics;

    public PaymentTransitions(OrderRepository orders, PaymentRepository payments, Outbox outbox, JdbcClient jdbc,
            PaymentsProperties properties, MeterRegistry metrics) {
        this.orders = orders;
        this.payments = payments;
        this.outbox = outbox;
        this.jdbc = jdbc;
        this.properties = properties;
        this.metrics = metrics;
    }

    /**
     * Starts an attempt. The order lock plus the in-flight check mean a second attempt cannot start
     * while the first might still succeed, which is how a customer would end up paying twice.
     */
    @Transactional
    public Payment create(String orderId, Instrument instrument) {
        Order order = orders.lock(orderId).orElseThrow(() -> ApiException.notFound("order"));
        if (!order.payable(Instant.now())) {
            throw ApiException.conflict("order_not_payable", "This order is already paid or has expired");
        }
        if (payments.existsByOrderIdAndStatusIn(orderId, IN_FLIGHT)) {
            throw ApiException.conflict("payment_in_progress",
                    "We are still confirming an earlier payment for this order. Please do not pay again.");
        }
        order.attempted();
        Payment p = payments.saveAndFlush(Payment.create(order, instrument));
        audit(p, null, null, Actor.CHECKOUT);
        return p;
    }

    @Transactional
    public void recordRisk(String id, int score, List<String> reasons) {
        Payment p = lock(id);
        p.setRiskScore(score);
        p.setRiskReasons(reasons);
    }

    @Transactional
    public Payment markPending(String id, String bankTxnId, String reason, Actor actor) {
        Payment p = lock(id);
        if (p.getStatus() != PaymentStatus.CREATED) {
            return p; // a fast callback may already have decided it
        }
        if (bankTxnId != null) {
            p.setBankTxnId(bankTxnId);
        }
        p.setNextInquiryAt(Instant.now().plus(properties.inquiry().delay(0)));
        move(p, PaymentStatus.PENDING, reason, actor);
        return p;
    }

    @Transactional
    public Payment authorize(String id, String bankTxnId, Actor actor) {
        Order order = lockOrderOf(id);
        Payment p = lock(id);
        if (p.getStatus() == PaymentStatus.AUTHORIZED || p.getStatus().isPaid()) {
            return p;
        }
        p.setBankTxnId(bankTxnId);
        p.setAuthorizedAt(Instant.now());
        p.setInquiryAttempts(0);
        p.setNextInquiryAt(null);
        move(p, PaymentStatus.AUTHORIZED, null, actor);
        if (order.getCaptureMode() == CaptureMode.AUTO) {
            plan(p, PendingAction.CAPTURE);
        }
        publish(Topics.PAYMENT_AUTHORIZED, p);
        return p;
    }

    @Transactional
    public Payment capture(String id, String bankTxnId, Actor actor) {
        Order order = lockOrderOf(id);
        Payment p = lock(id);
        if (p.getStatus().isPaid()) {
            return p;
        }
        int feeBps = p.getMethod() == Method.CARD ? order.getCardFeeBps() : order.getUpiFeeBps();
        var fees = FeeCalculator.calculate(p.getAmount(), feeBps, order.getFixedFeePaise(), order.getGstBps());
        p.setBankTxnId(bankTxnId);
        p.setFee(fees.fee());
        p.setGst(fees.gst());
        p.setCapturedAt(Instant.now());
        p.setPendingAction(null);
        p.setNextInquiryAt(null);
        move(p, PaymentStatus.CAPTURED, null, actor);
        order.paid();
        publish(Topics.PAYMENT_CAPTURED, p);
        outbox.save(Topics.ORDER_PAID, order.getId(), order.getMerchantId(),
                Map.of("order", OrderView.of(order), "payment", PaymentView.of(p)));
        return p;
    }

    @Transactional
    public Payment fail(String id, String errorCode, String message, Actor actor) {
        Payment p = lock(id);
        if (p.getStatus() == PaymentStatus.FAILED) {
            return p;
        }
        p.setErrorCode(errorCode);
        p.setErrorMessage(message);
        p.setNextInquiryAt(null);
        move(p, PaymentStatus.FAILED, errorCode, actor);
        publish(Topics.PAYMENT_FAILED, p);
        return p;
    }

    @Transactional
    public Payment voided(String id, String reason, Actor actor) {
        Payment p = lock(id);
        if (p.getStatus() == PaymentStatus.VOIDED) {
            return p;
        }
        p.setPendingAction(null);
        p.setNextInquiryAt(null);
        move(p, PaymentStatus.VOIDED, reason, actor);
        publish(Topics.PAYMENT_VOIDED, p);
        return p;
    }

    /**
     * Commits to capturing or voiding before the bank is called. The two exclude each other, and if we
     * crash or get no reply the inquiry job finishes what was started.
     */
    @Transactional
    public Payment request(String id, UUID merchantId, PendingAction action) {
        Payment p = lock(id);
        if (merchantId != null && !merchantId.equals(p.getMerchantId())) {
            throw ApiException.notFound("payment");
        }
        if (p.getStatus() != PaymentStatus.AUTHORIZED) {
            throw ApiException.conflict("invalid_state",
                    "Payment is " + p.getStatus() + "; only AUTHORIZED payments can be captured or voided");
        }
        if (p.getPendingAction() != null && p.getPendingAction() != action) {
            throw ApiException.conflict("invalid_state", "A " + p.getPendingAction() + " is already in progress");
        }
        plan(p, action);
        return p;
    }

    /** Called when a refund is confirmed by the bank. */
    @Transactional
    public void refunded(String id, long totalProcessed) {
        Payment p = lock(id);
        PaymentStatus next = totalProcessed == p.getAmount()
                ? PaymentStatus.REFUNDED : PaymentStatus.PARTIALLY_REFUNDED;
        move(p, next, "refunded " + totalProcessed, Actor.REFUND_WORKER);
    }

    /** No final answer yet: ask again later, waiting longer each time. */
    @Transactional
    public void postponeInquiry(String id) {
        Payment p = lock(id);
        if (p.getStatus().isFinal() || p.getStatus().isPaid()) {
            return;
        }
        p.setInquiryAttempts(p.getInquiryAttempts() + 1);
        p.setNextInquiryAt(Instant.now().plus(properties.inquiry().delay(p.getInquiryAttempts())));
    }

    private void plan(Payment p, PendingAction action) {
        p.setPendingAction(action);
        // Late enough that the job does not race the call that is about to be made.
        p.setNextInquiryAt(Instant.now().plus(properties.bank().timeout()).plusSeconds(5));
    }

    private void move(Payment p, PaymentStatus next, String reason, Actor actor) {
        PaymentStatus from = p.getStatus();
        if (!from.canMoveTo(next)) {
            log.warn("Refused to move payment {} from {} to {} ({})", p.getId(), from, next, actor);
            throw ApiException.conflict("invalid_state", "Payment cannot move from " + from + " to " + next);
        }
        p.setStatus(next);
        payments.saveAndFlush(p);
        audit(p, from, reason, actor);
        metrics.counter("payments_total", "method", p.getMethod().name(), "status", next.name()).increment();
        if (next == PaymentStatus.CAPTURED || next == PaymentStatus.FAILED) {
            metrics.timer("payment_latency_seconds", "method", p.getMethod().name())
                    .record(Duration.between(p.getCreatedAt(), Instant.now()));
        }
    }

    private void audit(Payment p, PaymentStatus from, String reason, Actor actor) {
        jdbc.sql("INSERT INTO payment_events (payment_id, from_status, to_status, reason, actor) VALUES (?, ?, ?, ?, ?)")
                .params(p.getId(), from == null ? null : from.name(), p.getStatus().name(), reason, actor.name())
                .update();
    }

    private void publish(String topic, Payment p) {
        outbox.save(topic, p.getId(), p.getMerchantId(), Map.of("payment", PaymentView.of(p)));
    }

    private Order lockOrderOf(String paymentId) {
        return payments.orderIdOf(paymentId).flatMap(orders::lock)
                .orElseThrow(() -> ApiException.notFound("payment"));
    }

    private Payment lock(String id) {
        return payments.lock(id).orElseThrow(() -> ApiException.notFound("payment"));
    }
}
