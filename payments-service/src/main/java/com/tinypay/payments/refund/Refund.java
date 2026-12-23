package com.tinypay.payments.refund;

import com.tinypay.common.Ids;
import com.tinypay.payments.payment.Payment;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.Version;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

@Entity
@Table(name = "refunds")
@Getter
@Setter(AccessLevel.PACKAGE)
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class Refund {

    @Id
    private String id;
    private String paymentId;
    private UUID merchantId;
    private long amount;
    @Enumerated(EnumType.STRING)
    private RefundStatus status;
    private String reason;
    private String bankReference;
    private String errorCode;
    private int inquiryAttempts;
    private Instant nextInquiryAt;
    private Instant createdAt;
    private Instant processedAt;
    @Version
    private long version;

    static Refund create(Payment p, long amount, String reason, Instant firstInquiry) {
        Refund r = new Refund();
        r.id = Ids.of("rfnd");
        r.paymentId = p.getId();
        r.merchantId = p.getMerchantId();
        r.amount = amount;
        r.status = RefundStatus.CREATED;
        r.reason = reason;
        r.createdAt = Instant.now().truncatedTo(ChronoUnit.MICROS);
        r.bankReference = Payment.newBankReference("RF", r.createdAt);
        r.nextInquiryAt = firstInquiry;
        return r;
    }

    boolean open() {
        return status == RefundStatus.CREATED || status == RefundStatus.PENDING;
    }
}
