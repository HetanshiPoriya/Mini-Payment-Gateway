package com.tinypay.payments.inquiry;

import com.tinypay.payments.PaymentsProperties;
import com.tinypay.payments.bank.BankConnector;
import com.tinypay.payments.payment.Actor;
import com.tinypay.payments.payment.PaymentOrchestrator;
import com.tinypay.payments.payment.PaymentRepository;
import com.tinypay.payments.refund.RefundProcessor;
import com.tinypay.payments.refund.RefundRepository;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PreDestroy;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.data.domain.Limit;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Asks the bank about anything we do not have a final answer for. */
@Component
public class PendingPaymentResolver {

    private static final Logger log = LoggerFactory.getLogger(PendingPaymentResolver.class);
    private static final Limit BATCH = Limit.of(200);

    private final PaymentRepository payments;
    private final RefundRepository refunds;
    private final BankConnector bank;
    private final BankResultApplier applier;
    private final PaymentOrchestrator orchestrator;
    private final RefundProcessor refundProcessor;
    private final PaymentsProperties properties;
    private final ExecutorService pool = Executors.newFixedThreadPool(16, Thread.ofVirtual().factory());

    public PendingPaymentResolver(PaymentRepository payments, RefundRepository refunds, BankConnector bank,
            BankResultApplier applier, PaymentOrchestrator orchestrator, RefundProcessor refundProcessor,
            PaymentsProperties properties, MeterRegistry metrics, JdbcClient jdbc) {
        this.payments = payments;
        this.refunds = refunds;
        this.bank = bank;
        this.applier = applier;
        this.orchestrator = orchestrator;
        this.refundProcessor = refundProcessor;
        this.properties = properties;
        metrics.gauge("payments_pending_current", jdbc, db -> number(db,
                "SELECT count(*) FROM payments WHERE status = 'PENDING'"));
        metrics.gauge("payments_pending_oldest_age_seconds", jdbc, db -> number(db,
                "SELECT COALESCE(EXTRACT(EPOCH FROM now() - min(created_at)), 0) FROM payments WHERE status = 'PENDING'"));
    }

    @Scheduled(fixedDelayString = "${payments.inquiry.poll-ms:2000}")
    @SchedulerLock(name = "pendingPaymentResolver")
    public void resolvePayments() {
        Instant now = Instant.now();
        forEach(payments.dueForInquiry(now, now.minus(properties.inquiry().stuckAfter()), BATCH), id -> {
            var p = payments.findById(id).orElseThrow();
            applier.apply(p, bank.status(p.getBankReference()), Actor.INQUIRY_JOB, false);
        });
    }

    @Scheduled(fixedDelayString = "${payments.inquiry.poll-ms:2000}")
    @SchedulerLock(name = "pendingRefundResolver")
    public void resolveRefunds() {
        forEach(refunds.dueForInquiry(Instant.now(), BATCH), refundProcessor::inquire);
    }

    /** Holds that were never captured are released after five days. */
    @Scheduled(fixedDelay = 60_000)
    @SchedulerLock(name = "authExpiry")
    public void releaseExpiredHolds() {
        forEach(payments.authorizedBefore(Instant.now().minus(properties.authTtl()), BATCH),
                id -> orchestrator.voidAuth(id, null, Actor.EXPIRY_JOB));
    }

    private void forEach(List<String> ids, Consumer<String> work) {
        List<Callable<Void>> tasks = ids.stream().<Callable<Void>>map(id -> () -> {
            MDC.put("payment_id", id);
            try {
                work.accept(id);
            } catch (RuntimeException e) {
                log.warn("Could not resolve {}, will try again", id, e); // one bad row must not stop the rest
            } finally {
                MDC.clear();
            }
            return null;
        }).toList();
        try {
            pool.invokeAll(tasks);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static double number(JdbcClient db, String sql) {
        return db.sql(sql).query(Double.class).single();
    }

    @PreDestroy
    void stop() {
        pool.shutdown();
    }
}
