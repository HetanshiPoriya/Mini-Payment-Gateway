package com.tinypay.mockbank;

import com.tinypay.common.Ids;
import com.tinypay.common.web.ApiException;
import java.time.Duration;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** The bank's record of transactions. Repeating a reference returns the first result. */
@Service
public class BankLedger {

    public record Txn(String reference, String bankTxnId, String type, String parentTxnId, long amount, String status,
                      String errorCode, OffsetDateTime createdAt) {}

    public record UpiPlan(String outcome, Duration delay, Duration expiry) {}

    private static final String COLUMNS =
            "reference, bank_txn_id, type, parent_txn_id, amount, status, error_code, created_at";

    private final JdbcClient jdbc;

    public BankLedger(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public Txn find(String reference) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM bank_transactions WHERE reference = ?")
                .param(reference).query(Txn.class).optional().orElse(null);
    }

    public Txn authorize(String reference, long amount, String maskedPan, String errorCode) {
        return record(reference, "CARD", null, amount, errorCode == null ? "AUTHORIZED" : "FAILED", errorCode,
                maskedPan, null);
    }

    public Txn payout(String reference, long amount, String maskedAccount) {
        return record(reference, "PAYOUT", null, amount, "PROCESSED", null, maskedAccount, null);
    }

    public Txn collect(String reference, long amount, String vpa, UpiPlan plan) {
        return record(reference, "UPI", null, amount, "PENDING", null, vpa, plan);
    }

    @Transactional
    public Txn capture(String reference, long amount) {
        Txn txn = lock(reference);
        if ("AUTHORIZED".equals(txn.status()) && txn.amount() == amount) {
            return move(reference, "CAPTURED");
        }
        return txn; // already captured or voided: report where it stands
    }

    @Transactional
    public Txn voidAuth(String reference) {
        Txn txn = lock(reference);
        return "AUTHORIZED".equals(txn.status()) ? move(reference, "VOIDED") : txn;
    }

    @Transactional
    public Txn refund(String refundReference, String bankTxnId, long amount) {
        Txn existing = find(refundReference);
        if (existing != null) {
            return existing;
        }
        Txn original = jdbc.sql("SELECT " + COLUMNS + " FROM bank_transactions WHERE bank_txn_id = ? FOR UPDATE")
                .param(bankTxnId).query(Txn.class).optional()
                .orElseThrow(() -> ApiException.notFound("transaction"));
        long refunded = jdbc.sql("SELECT COALESCE(SUM(amount), 0) FROM bank_transactions "
                + "WHERE parent_txn_id = ? AND type = 'REFUND' AND status = 'PROCESSED'")
                .param(bankTxnId).query(Long.class).single();
        boolean ok = "CAPTURED".equals(original.status()) && refunded + amount <= original.amount();
        return record(refundReference, "REFUND", bankTxnId, amount, ok ? "PROCESSED" : "FAILED",
                ok ? null : "REFUND_NOT_ALLOWED", null, null);
    }

    /** Applies the customer's decision on every UPI request that is due, and returns what changed. */
    @Transactional
    public List<Txn> settleDueUpi() {
        return jdbc.sql("""
                UPDATE bank_transactions SET status = upi_outcome,
                       error_code = CASE WHEN upi_outcome = 'FAILED' THEN 'DECLINED_BY_CUSTOMER' END
                WHERE reference IN (SELECT reference FROM bank_transactions
                                    WHERE status = 'PENDING' AND respond_at <= now()
                                    ORDER BY respond_at LIMIT 100 FOR UPDATE SKIP LOCKED)
                RETURNING\s""" + COLUMNS).query(Txn.class).list();
    }

    /** Requests nobody answered. No callback is sent for these, so TinyPay has to ask. */
    public void expireUpi() {
        jdbc.sql("UPDATE bank_transactions SET status = 'FAILED', error_code = 'EXPIRED' "
                + "WHERE status = 'PENDING' AND expires_at <= now()").update();
    }

    public List<Txn> on(LocalDate date) {
        return jdbc.sql("SELECT " + COLUMNS + """
                 FROM bank_transactions
                WHERE created_at >= (CAST(:d AS date))::timestamp AT TIME ZONE 'Asia/Kolkata'
                  AND created_at <  (CAST(:d AS date) + 1)::timestamp AT TIME ZONE 'Asia/Kolkata'
                ORDER BY created_at, reference""").param("d", date).query(Txn.class).list();
    }

    /** Test helper: corrupts the bank's side so that reconciliation has something to find. */
    public void tamper(String reference, Long amount, String status, boolean delete) {
        if (delete) {
            jdbc.sql("DELETE FROM bank_transactions WHERE reference = ?").param(reference).update();
            return;
        }
        jdbc.sql("UPDATE bank_transactions SET amount = COALESCE(CAST(? AS bigint), amount), "
                + "status = COALESCE(?, status) WHERE reference = ?").params(amount, status, reference).update();
    }

    private Txn record(String reference, String type, String parent, long amount, String status, String errorCode,
            String instrument, UpiPlan plan) {
        jdbc.sql("""
                INSERT INTO bank_transactions (reference, bank_txn_id, type, parent_txn_id, amount, status, error_code,
                                               instrument, upi_outcome, respond_at, expires_at)
                VALUES (:ref, :id, :type, :parent, :amount, :status, :error, :instrument, :outcome,
                        now() + make_interval(secs => CAST(:delay AS double precision)),
                        now() + make_interval(secs => CAST(:expiry AS double precision)))
                ON CONFLICT (reference) DO NOTHING""")
                .param("ref", reference)
                .param("id", ("PAYOUT".equals(type) ? "UTR" : "BNK") + Ids.upper(16))
                .param("type", type).param("parent", parent).param("amount", amount).param("status", status)
                .param("error", errorCode).param("instrument", instrument)
                .param("outcome", plan == null ? null : plan.outcome())
                .param("delay", plan == null || plan.delay() == null ? null : plan.delay().toMillis() / 1000.0)
                .param("expiry", plan == null ? null : plan.expiry().toMillis() / 1000.0)
                .update();
        return find(reference);
    }

    private Txn lock(String reference) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM bank_transactions WHERE reference = ? FOR UPDATE")
                .param(reference).query(Txn.class).optional()
                .orElseThrow(() -> ApiException.notFound("transaction"));
    }

    private Txn move(String reference, String status) {
        jdbc.sql("UPDATE bank_transactions SET status = ? WHERE reference = ?").params(status, reference).update();
        return find(reference);
    }
}
