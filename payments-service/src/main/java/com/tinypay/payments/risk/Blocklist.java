package com.tinypay.payments.risk;

import com.tinypay.common.web.ApiException;
import com.tinypay.payments.payment.Payment;
import com.tinypay.payments.payment.PaymentRepository;
import java.time.OffsetDateTime;
import java.util.List;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

@Service
public class Blocklist {

    private final JdbcClient jdbc;
    private final PaymentRepository payments;

    public Blocklist(JdbcClient jdbc, PaymentRepository payments) {
        this.jdbc = jdbc;
        this.payments = payments;
    }

    public record Entry(String fingerprint, String last4, String reason, OffsetDateTime createdAt) {}

    public boolean contains(String fingerprint) {
        return jdbc.sql("SELECT EXISTS (SELECT 1 FROM blocked_cards WHERE fingerprint = ?)").param(fingerprint)
                .query(Boolean.class).single();
    }

    /** Blocks the card behind a payment, so nobody ever has to type a card number into an admin tool. */
    public void blockCardOf(String paymentId, String reason) {
        Payment p = payments.findById(paymentId).orElseThrow(() -> ApiException.notFound("payment"));
        if (p.getCardFingerprint() == null) {
            throw ApiException.badRequest("not_a_card_payment", "This payment did not use a card", "payment_id");
        }
        jdbc.sql("INSERT INTO blocked_cards (fingerprint, last4, reason) VALUES (?, ?, ?) ON CONFLICT DO NOTHING")
                .params(p.getCardFingerprint(), p.getCardLast4(), reason).update();
    }

    public void unblock(String fingerprint) {
        jdbc.sql("DELETE FROM blocked_cards WHERE fingerprint = ?").param(fingerprint).update();
    }

    public List<Entry> all() {
        return jdbc.sql("SELECT fingerprint, last4, reason, created_at FROM blocked_cards ORDER BY created_at DESC")
                .query(Entry.class).list();
    }
}
