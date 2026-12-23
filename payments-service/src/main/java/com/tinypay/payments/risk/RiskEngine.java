package com.tinypay.payments.risk;

import com.tinypay.payments.PaymentsProperties;
import com.tinypay.payments.payment.Payment;
import com.tinypay.payments.payment.PaymentRepository;
import com.tinypay.payments.payment.PaymentStatus;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

/** Simple additive rules. Every point comes with a reason, which is stored on the payment. */
@Component
public class RiskEngine {

    private static final Logger log = LoggerFactory.getLogger(RiskEngine.class);
    private static final int REJECT_AT = 80;
    private static final Duration WINDOW = Duration.ofMinutes(10);

    private final StringRedisTemplate redis;
    private final PaymentRepository payments;
    private final Blocklist blocklist;
    private final PaymentsProperties.Risk limits;

    public RiskEngine(StringRedisTemplate redis, PaymentRepository payments, Blocklist blocklist,
            PaymentsProperties properties) {
        this.redis = redis;
        this.payments = payments;
        this.blocklist = blocklist;
        this.limits = properties.risk();
    }

    public record Decision(boolean rejected, int score, List<String> reasons) {}

    public Decision evaluate(Payment p, long maxTxnPaise, String ip) {
        int score = 0;
        List<String> reasons = new ArrayList<>();
        String fingerprint = p.getCardFingerprint();
        if (fingerprint != null && count("risk:card:" + fingerprint) > limits.maxCardAttempts()) {
            score += 50;
            reasons.add("card used more than " + limits.maxCardAttempts() + " times in 10 minutes");
        }
        if (ip != null && count("risk:ip:" + ip) > limits.maxIpAttempts()) {
            score += 30;
            reasons.add("too many attempts from one IP address");
        }
        if (p.getAmount() > maxTxnPaise) {
            score += 100;
            reasons.add("amount above the merchant's limit");
        }
        if (fingerprint != null && blocklist.contains(fingerprint)) {
            score += 100;
            reasons.add("blocked card");
        }
        if (payments.countByOrderIdAndStatus(p.getOrderId(), PaymentStatus.FAILED) >= 3) {
            score += 40;
            reasons.add("several failed attempts on this order");
        }
        return new Decision(score >= REJECT_AT, score, reasons);
    }

    /** Counts within a window. If Redis is down the velocity rules are skipped, not the payment. */
    private long count(String key) {
        try {
            Long n = redis.opsForValue().increment(key);
            if (n != null && n == 1) {
                redis.expire(key, WINDOW);
            }
            return n == null ? 0 : n;
        } catch (DataAccessException e) {
            log.warn("Redis unavailable, skipping a velocity rule");
            return 0;
        }
    }
}
