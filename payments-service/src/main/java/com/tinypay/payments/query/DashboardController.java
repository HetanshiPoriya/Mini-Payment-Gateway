package com.tinypay.payments.query;

import com.tinypay.common.Headers;
import com.tinypay.common.web.ApiException;
import com.tinypay.payments.payment.Payment;
import com.tinypay.payments.payment.PaymentRepository;
import com.tinypay.payments.payment.PaymentView;
import com.tinypay.payments.refund.RefundRepository;
import com.tinypay.payments.refund.RefundView;
import com.tinypay.payments.risk.Blocklist;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** Extra detail for the dashboard: today's numbers, payment timelines and the card blocklist. */
@RestController
public class DashboardController {

    private static final String TODAY = """
             merchant_id = :m AND created_at >= date_trunc('day', now() AT TIME ZONE 'Asia/Kolkata')
                                                AT TIME ZONE 'Asia/Kolkata' """;

    private final JdbcClient jdbc;
    private final PaymentRepository payments;
    private final RefundRepository refunds;
    private final Blocklist blocklist;

    public DashboardController(JdbcClient jdbc, PaymentRepository payments, RefundRepository refunds,
            Blocklist blocklist) {
        this.jdbc = jdbc;
        this.payments = payments;
        this.refunds = refunds;
        this.blocklist = blocklist;
    }

    public record MethodStats(String method, long total, long succeeded, long failed) {}

    public record FailureReason(String errorCode, long count) {}

    public record Stats(long volume, long paymentCount, long pending, Double successRate, List<MethodStats> byMethod,
                        List<FailureReason> failures) {}

    public record TimelineEntry(String fromStatus, String toStatus, String reason, String actor,
                                OffsetDateTime createdAt) {}

    public record Detail(PaymentView payment, String bankReference, Integer riskScore, List<String> riskReasons,
                         List<TimelineEntry> timeline, List<RefundView> refunds) {}

    public record BlockRequest(@NotBlank String paymentId, @Size(max = 255) String reason) {}

    @GetMapping("/dashboard/stats")
    Stats stats(@RequestHeader(Headers.MERCHANT_ID) UUID merchant) {
        String succeeded = "status IN ('CAPTURED', 'PARTIALLY_REFUNDED', 'REFUNDED')";
        List<MethodStats> methods = jdbc.sql("SELECT method, count(*) AS total, count(*) FILTER (WHERE " + succeeded
                + ") AS succeeded, count(*) FILTER (WHERE status = 'FAILED') AS failed FROM payments WHERE " + TODAY
                + " GROUP BY method ORDER BY method").param("m", merchant).query(MethodStats.class).list();
        List<FailureReason> failures = jdbc.sql("SELECT error_code, count(*) AS count FROM payments WHERE " + TODAY
                + " AND status = 'FAILED' GROUP BY error_code ORDER BY 2 DESC LIMIT 5")
                .param("m", merchant).query(FailureReason.class).list();
        long volume = jdbc.sql("SELECT COALESCE(SUM(amount), 0) FROM payments WHERE " + TODAY + " AND " + succeeded)
                .param("m", merchant).query(Long.class).single();
        long pending = jdbc.sql("SELECT count(*) FROM payments WHERE merchant_id = :m AND status = 'PENDING'")
                .param("m", merchant).query(Long.class).single();
        long ok = methods.stream().mapToLong(MethodStats::succeeded).sum();
        long decided = ok + methods.stream().mapToLong(MethodStats::failed).sum();
        return new Stats(volume, methods.stream().mapToLong(MethodStats::total).sum(), pending,
                decided == 0 ? null : (double) ok / decided, methods, failures);
    }

    @GetMapping("/dashboard/payments/{id}/detail")
    Detail detail(@RequestHeader(Headers.MERCHANT_ID) UUID merchant, @PathVariable String id) {
        Payment p = payments.findByIdAndMerchantId(id, merchant)
                .orElseThrow(() -> ApiException.notFound("payment"));
        List<TimelineEntry> timeline = jdbc.sql("SELECT from_status, to_status, reason, actor, created_at "
                + "FROM payment_events WHERE payment_id = ? ORDER BY id").param(id).query(TimelineEntry.class).list();
        return new Detail(PaymentView.of(p), p.getBankReference(), p.getRiskScore(), p.getRiskReasons(), timeline,
                refunds.findByPaymentIdOrderByCreatedAt(id).stream().map(RefundView::of).toList());
    }

    @GetMapping("/admin/blocklist")
    List<Blocklist.Entry> blocked() {
        return blocklist.all();
    }

    @PostMapping("/admin/blocklist")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void block(@Valid @RequestBody BlockRequest body) {
        blocklist.blockCardOf(body.paymentId(), body.reason());
    }

    @DeleteMapping("/admin/blocklist/{fingerprint}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void unblock(@PathVariable String fingerprint) {
        blocklist.unblock(fingerprint);
    }
}
