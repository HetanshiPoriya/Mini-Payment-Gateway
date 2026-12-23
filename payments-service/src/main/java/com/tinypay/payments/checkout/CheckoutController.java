package com.tinypay.payments.checkout;

import com.tinypay.common.Headers;
import com.tinypay.common.Tokens;
import com.tinypay.common.web.ApiException;
import com.tinypay.payments.card.CardValidator;
import com.tinypay.payments.merchant.MerchantClient;
import com.tinypay.payments.order.CaptureMode;
import com.tinypay.payments.order.Order;
import com.tinypay.payments.order.OrderRepository;
import com.tinypay.payments.order.OrderStatus;
import com.tinypay.payments.payment.Payment;
import com.tinypay.payments.payment.PaymentOrchestrator;
import com.tinypay.payments.payment.PaymentRepository;
import com.tinypay.payments.payment.PaymentStatus;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import java.time.Clock;
import java.time.Duration;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.Resource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.util.UriComponentsBuilder;

/**
 * The hosted checkout page and its API. The page holds a 15-minute token for one order and sends it in
 * a header, never a cookie, so another site cannot make the browser pay (CSRF).
 */
@RestController
@RequestMapping("/checkout")
public class CheckoutController {

    private static final Duration SESSION = Duration.ofMinutes(15);

    private final Tokens tokens;
    private final MerchantClient merchants;
    private final OrderRepository orders;
    private final PaymentRepository payments;
    private final PaymentOrchestrator orchestrator;

    public CheckoutController(Tokens tokens, MerchantClient merchants, OrderRepository orders,
            PaymentRepository payments, PaymentOrchestrator orchestrator) {
        this.tokens = tokens;
        this.merchants = merchants;
        this.orders = orders;
        this.payments = payments;
        this.orchestrator = orchestrator;
    }

    public record SessionRequest(@NotBlank String orderId, @NotBlank String keyId) {}

    public record Session(String token, String merchantName, long amount, String currency, OrderStatus status,
                          long expiresAt, String currentPaymentId) {}

    public record CardRequest(@NotBlank String number, @NotNull Integer expMonth, @NotNull Integer expYear,
                              @NotBlank String cvv) {

        @Override
        public String toString() {
            return "CardRequest[****]";
        }
    }

    public record UpiRequest(@NotBlank @Pattern(regexp = "[a-zA-Z0-9._-]{2,64}@okmock",
            message = "must be a test UPI ID ending in @okmock") String vpa) {}

    /** What the page shows. SUCCESS comes with a signature the merchant can verify. */
    public record Result(String paymentId, String orderId, String state, String errorCode, String message,
                         String signature, String redirectUrl) {}

    @GetMapping
    ResponseEntity<Resource> page() {
        return ResponseEntity.ok().contentType(MediaType.TEXT_HTML)
                .header("Content-Security-Policy", "default-src 'none'; style-src 'self'; script-src 'self'; "
                        + "connect-src 'self'; img-src 'self' data:; base-uri 'none'; form-action 'none'; "
                        + "frame-ancestors 'none'")
                .header("Referrer-Policy", "no-referrer")
                .header(HttpHeaders.CACHE_CONTROL, "no-store")
                .body(new ClassPathResource("static/checkout/checkout.html"));
    }

    @PostMapping("/api/session")
    Session session(@Valid @RequestBody SessionRequest r) {
        UUID merchantId = merchants.ownerOfKey(r.keyId());
        Order order = orders.findByIdAndMerchantId(r.orderId(), merchantId)
                .orElseThrow(() -> ApiException.notFound("order"));
        // After a page reload, carry on with the latest attempt instead of offering to pay again.
        String current = payments.findByOrderIdOrderByCreatedAt(order.getId()).stream()
                .filter(p -> p.getStatus() != PaymentStatus.FAILED && p.getStatus() != PaymentStatus.VOIDED)
                .map(Payment::getId).reduce((a, b) -> b).orElse(null);
        return new Session(tokens.issue(Tokens.CHECKOUT, order.getId(), Map.of(), SESSION), order.getMerchantName(),
                order.getAmount(), order.getCurrency(), order.getStatus(), order.getExpiresAt().getEpochSecond(),
                current);
    }

    @PostMapping("/api/pay/card")
    Result card(@RequestHeader(HttpHeaders.AUTHORIZATION) String authorization,
            @RequestHeader(name = Headers.CLIENT_IP, required = false) String ip,
            @Valid @RequestBody CardRequest r) {
        String orderId = orderOf(authorization);
        var card = CardValidator.validate(r.number(), r.expMonth(), r.expYear(), r.cvv(), Clock.systemUTC());
        return result(orchestrator.payWithCard(orderId, card, ip));
    }

    @PostMapping("/api/pay/upi")
    Result upi(@RequestHeader(HttpHeaders.AUTHORIZATION) String authorization,
            @RequestHeader(name = Headers.CLIENT_IP, required = false) String ip,
            @Valid @RequestBody UpiRequest r) {
        return result(orchestrator.payWithUpi(orderOf(authorization), r.vpa().toLowerCase(Locale.ROOT), ip));
    }

    @GetMapping("/api/payments/{id}/status")
    Result status(@RequestHeader(HttpHeaders.AUTHORIZATION) String authorization, @PathVariable String id) {
        String orderId = orderOf(authorization);
        return result(payments.findById(id).filter(p -> p.getOrderId().equals(orderId))
                .orElseThrow(() -> ApiException.notFound("payment")));
    }

    private String orderOf(String authorization) {
        String token = authorization.startsWith("Bearer ") ? authorization.substring(7) : "";
        return tokens.verify(Tokens.CHECKOUT, token)
                .orElseThrow(() -> ApiException.unauthorized("checkout_expired",
                        "This checkout session has expired. Please reload the page."))
                .getSubject();
    }

    private Result result(Payment p) {
        Order order = orders.findById(p.getOrderId()).orElseThrow();
        boolean held = p.getStatus() == PaymentStatus.AUTHORIZED && order.getCaptureMode() == CaptureMode.MANUAL;
        if (p.getStatus().isPaid() || held) {
            String signature = merchants.sign(p.getMerchantId(), p.getOrderId() + "|" + p.getId());
            String redirect = order.getCallbackUrl() == null ? null
                    : UriComponentsBuilder.fromUriString(order.getCallbackUrl())
                            .queryParam("payment_id", p.getId()).queryParam("order_id", p.getOrderId())
                            .queryParam("signature", signature).build().toUriString();
            return new Result(p.getId(), p.getOrderId(), "SUCCESS", null, null, signature, redirect);
        }
        if (p.getStatus() == PaymentStatus.FAILED || p.getStatus() == PaymentStatus.VOIDED) {
            return new Result(p.getId(), p.getOrderId(), "FAILED", p.getErrorCode(), p.getErrorMessage(), null, null);
        }
        return new Result(p.getId(), p.getOrderId(), "PROCESSING", null, null, null, null);
    }
}
