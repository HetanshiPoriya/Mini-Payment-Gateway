package com.tinypay.payments.order;

import com.tinypay.common.web.ApiException;
import com.tinypay.payments.PaymentsProperties;
import com.tinypay.payments.merchant.MerchantClient;
import com.tinypay.payments.merchant.MerchantClient.Merchant;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.util.Map;
import java.util.UUID;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class OrderService {

    private static final Logger log = LoggerFactory.getLogger(OrderService.class);

    private final OrderRepository orders;
    private final MerchantClient merchants;
    private final PaymentsProperties properties;

    public OrderService(OrderRepository orders, MerchantClient merchants, PaymentsProperties properties) {
        this.orders = orders;
        this.merchants = merchants;
        this.properties = properties;
    }

    public record CreateOrder(@NotNull @Min(value = 100, message = "must be at least 100 paise") Long amount,
                              @Pattern(regexp = "INR", message = "must be INR") String currency,
                              @Size(max = 64) String receipt,
                              @Size(max = 15) Map<@Size(max = 40) String, @Size(max = 255) String> notes,
                              @Size(max = 500) @Pattern(regexp = "https?://[^\\s]+", message = "must be an http(s) URL")
                              String callbackUrl,
                              CaptureMode captureMode) {}

    /** Looks the merchant up first, so the network call stays outside the database transaction. */
    public Merchant merchant(UUID merchantId) {
        return merchants.get(merchantId);
    }

    @Transactional
    public OrderView create(Merchant merchant, CreateOrder r) {
        if (r.amount() > properties.maxOrderAmount()) {
            throw ApiException.badRequest("amount_too_large",
                    "amount must be at most " + properties.maxOrderAmount() + " paise", "amount");
        }
        Order order = Order.create(merchant, r.amount(), "INR", r.receipt(), r.notes(), r.callbackUrl(),
                r.captureMode() == null ? CaptureMode.AUTO : r.captureMode(), properties.orderTtl());
        try {
            return OrderView.of(orders.saveAndFlush(order));
        } catch (DataIntegrityViolationException e) {
            throw ApiException.badRequest("duplicate_receipt", "An order with this receipt already exists", "receipt");
        }
    }

    @Transactional(readOnly = true)
    public OrderView get(UUID merchantId, String id) {
        return OrderView.of(orders.findByIdAndMerchantId(id, merchantId)
                .orElseThrow(() -> ApiException.notFound("order")));
    }

    @Scheduled(fixedDelay = 30_000)
    @SchedulerLock(name = "orderExpiry")
    @Transactional
    public void expireOverdue() {
        int expired = orders.expireOverdue();
        if (expired > 0) {
            log.info("Expired {} unpaid orders", expired);
        }
    }
}
