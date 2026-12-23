package com.tinypay.payments.payment;

import com.tinypay.common.Ids;
import com.tinypay.common.web.ApiException;
import com.tinypay.payments.order.Order;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.Version;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

/** One attempt to pay an order. Status changes go through {@link PaymentTransitions} only. */
@Entity
@Table(name = "payments")
@Getter
@Setter(AccessLevel.PACKAGE)
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class Payment {

    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("yyMMdd").withZone(ZoneOffset.UTC);

    @Id
    private String id;
    private String orderId;
    private UUID merchantId;
    private long amount;
    private String currency;
    @Enumerated(EnumType.STRING)
    private Method method;
    @Enumerated(EnumType.STRING)
    private PaymentStatus status;
    @Enumerated(EnumType.STRING)
    private PendingAction pendingAction;
    private String cardToken;
    @JdbcTypeCode(SqlTypes.VARCHAR)
    private String cardLast4;
    private String cardNetwork;
    private String cardFingerprint;
    private String vpa;
    private String bankReference;
    private String bankTxnId;
    private String errorCode;
    private String errorMessage;
    private Integer riskScore;
    @JdbcTypeCode(SqlTypes.JSON)
    private List<String> riskReasons;
    private Long fee;
    private Long gst;
    private long amountRefunded;
    private int inquiryAttempts;
    private Instant nextInquiryAt;
    private Instant authorizedAt;
    private Instant capturedAt;
    private Instant createdAt;
    @Version
    private long version;

    /** How the customer is paying. Card details here are already tokenized. */
    public record Instrument(Method method, String cardToken, String last4, String network, String fingerprint,
                             String vpa) {

        public static Instrument card(String token, String last4, String network, String fingerprint) {
            return new Instrument(Method.CARD, token, last4, network, fingerprint, null);
        }

        public static Instrument upi(String vpa) {
            return new Instrument(Method.UPI, null, null, null, null, vpa);
        }
    }

    static Payment create(Order order, Instrument instrument) {
        Payment p = new Payment();
        p.id = Ids.of("pay");
        p.orderId = order.getId();
        p.merchantId = order.getMerchantId();
        p.amount = order.getAmount();
        p.currency = order.getCurrency();
        p.method = instrument.method();
        p.status = PaymentStatus.CREATED;
        p.cardToken = instrument.cardToken();
        p.cardLast4 = instrument.last4();
        p.cardNetwork = instrument.network();
        p.cardFingerprint = instrument.fingerprint();
        p.vpa = instrument.vpa();
        p.createdAt = Instant.now().truncatedTo(ChronoUnit.MICROS);
        p.bankReference = newBankReference("TP", p.createdAt);
        return p;
    }

    /** Our unique reference at the bank: the key for status inquiry and reconciliation. */
    public static String newBankReference(String prefix, Instant at) {
        return prefix + DAY.format(at) + Ids.upper(12);
    }

    public long refundable() {
        return status == PaymentStatus.CAPTURED || status == PaymentStatus.PARTIALLY_REFUNDED
                ? amount - amountRefunded : 0;
    }

    public void reserveRefund(long refund) {
        if (refund <= 0 || refund > refundable()) {
            throw ApiException.badRequest("amount_exceeds_refundable", "Max refundable is " + refundable(), "amount");
        }
        amountRefunded += refund;
    }

    public void releaseRefund(long refund) {
        amountRefunded -= refund;
    }
}
