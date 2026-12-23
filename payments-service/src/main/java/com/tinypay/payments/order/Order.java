package com.tinypay.payments.order;

import com.tinypay.common.Ids;
import com.tinypay.payments.merchant.MerchantClient.Merchant;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.Version;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Map;
import java.util.UUID;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

/** What a merchant wants to collect. It may see several payment attempts but only one success. */
@Entity
@Table(name = "orders")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class Order {

    @Id
    private String id;
    private UUID merchantId;
    private String merchantName;
    private long amount;
    private long amountPaid;
    private String currency;
    private String receipt;
    @JdbcTypeCode(SqlTypes.JSON)
    private Map<String, String> notes;
    private String callbackUrl;
    @Enumerated(EnumType.STRING)
    private CaptureMode captureMode;
    @Enumerated(EnumType.STRING)
    private OrderStatus status;
    private int attempts;
    private int cardFeeBps;
    private int upiFeeBps;
    private int fixedFeePaise;
    private int gstBps;
    private long maxTxnPaise;
    private Instant expiresAt;
    private Instant createdAt;
    @Version
    private long version;

    public static Order create(Merchant merchant, long amount, String currency, String receipt,
            Map<String, String> notes, String callbackUrl, CaptureMode captureMode, Duration ttl) {
        Order o = new Order();
        o.id = Ids.of("order");
        o.merchantId = merchant.id();
        o.merchantName = merchant.businessName();
        o.amount = amount;
        o.currency = currency;
        o.receipt = receipt;
        o.notes = notes;
        o.callbackUrl = callbackUrl;
        o.captureMode = captureMode;
        o.status = OrderStatus.CREATED;
        o.cardFeeBps = merchant.cardFeeBps();
        o.upiFeeBps = merchant.upiFeeBps();
        o.fixedFeePaise = merchant.fixedFeePaise();
        o.gstBps = merchant.gstBps();
        o.maxTxnPaise = merchant.maxTxnPaise();
        o.createdAt = Instant.now().truncatedTo(ChronoUnit.MICROS);
        o.expiresAt = o.createdAt.plus(ttl);
        return o;
    }

    public boolean payable(Instant now) {
        return (status == OrderStatus.CREATED || status == OrderStatus.ATTEMPTED) && now.isBefore(expiresAt);
    }

    public void attempted() {
        attempts++;
        status = OrderStatus.ATTEMPTED;
    }

    public void paid() {
        amountPaid = amount;
        status = OrderStatus.PAID;
    }
}
