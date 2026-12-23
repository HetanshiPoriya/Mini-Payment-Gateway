package com.tinypay.payments.query;

import com.tinypay.common.Headers;
import com.tinypay.common.web.ApiException;
import com.tinypay.payments.idempotency.IdempotencyService;
import com.tinypay.payments.order.Order;
import com.tinypay.payments.order.OrderRepository;
import com.tinypay.payments.order.OrderService;
import com.tinypay.payments.order.OrderStatus;
import com.tinypay.payments.order.OrderView;
import com.tinypay.payments.payment.Actor;
import com.tinypay.payments.payment.Payment;
import com.tinypay.payments.payment.PaymentOrchestrator;
import com.tinypay.payments.payment.PaymentRepository;
import com.tinypay.payments.payment.PaymentStatus;
import com.tinypay.payments.payment.PaymentView;
import com.tinypay.payments.refund.Refund;
import com.tinypay.payments.refund.RefundRepository;
import com.tinypay.payments.refund.RefundService;
import com.tinypay.payments.refund.RefundStatus;
import com.tinypay.payments.refund.RefundView;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import java.util.List;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Orders, payments and refunds. Merchants' servers use /v1 with an API key and the dashboard uses
 * /dashboard with a login; the gateway resolves both to the same merchant header.
 */
@RestController
@RequestMapping({"/v1", "/dashboard"})
public class MerchantApiController {

    private final OrderService orderService;
    private final OrderRepository orders;
    private final PaymentRepository payments;
    private final RefundRepository refunds;
    private final PaymentOrchestrator orchestrator;
    private final RefundService refundService;
    private final IdempotencyService idempotency;

    public MerchantApiController(OrderService orderService, OrderRepository orders, PaymentRepository payments,
            RefundRepository refunds, PaymentOrchestrator orchestrator, RefundService refundService,
            IdempotencyService idempotency) {
        this.orderService = orderService;
        this.orders = orders;
        this.payments = payments;
        this.refunds = refunds;
        this.orchestrator = orchestrator;
        this.refundService = refundService;
        this.idempotency = idempotency;
    }

    public record CaptureRequest(@Positive Long amount) {}

    public record RefundRequest(@Positive Long amount, @Size(max = 255) String reason) {}

    @PostMapping("/orders")
    ResponseEntity<String> createOrder(@RequestHeader(Headers.MERCHANT_ID) UUID merchant,
            @RequestHeader(name = Headers.IDEMPOTENCY_KEY, required = false) String key,
            @Valid @RequestBody OrderService.CreateOrder body) {
        var settings = orderService.merchant(merchant);
        return idempotency.inTransaction(merchant, key, "POST /orders", body, 201,
                () -> orderService.create(settings, body));
    }

    @GetMapping("/orders/{id}")
    OrderView order(@RequestHeader(Headers.MERCHANT_ID) UUID merchant, @PathVariable String id) {
        return orderService.get(merchant, id);
    }

    @GetMapping("/orders")
    Page<OrderView> orders(@RequestHeader(Headers.MERCHANT_ID) UUID merchant,
            @RequestParam(required = false) OrderStatus status, @RequestParam(required = false) Long from,
            @RequestParam(required = false) Long to, @RequestParam(required = false) String cursor,
            @RequestParam(required = false) Integer limit) {
        return Page.load(orders, new Page.Filter(merchant, status, from, to, cursor, limit), OrderView::of,
                Order::getCreatedAt, Order::getId);
    }

    @GetMapping("/orders/{id}/payments")
    List<PaymentView> attempts(@RequestHeader(Headers.MERCHANT_ID) UUID merchant, @PathVariable String id) {
        orderService.get(merchant, id);
        return payments.findByOrderIdOrderByCreatedAt(id).stream().map(PaymentView::of).toList();
    }

    @GetMapping("/payments/{id}")
    PaymentView payment(@RequestHeader(Headers.MERCHANT_ID) UUID merchant, @PathVariable String id) {
        return PaymentView.of(findPayment(merchant, id));
    }

    @GetMapping("/payments")
    Page<PaymentView> payments(@RequestHeader(Headers.MERCHANT_ID) UUID merchant,
            @RequestParam(required = false) PaymentStatus status, @RequestParam(required = false) Long from,
            @RequestParam(required = false) Long to, @RequestParam(required = false) String cursor,
            @RequestParam(required = false) Integer limit) {
        return Page.load(payments, new Page.Filter(merchant, status, from, to, cursor, limit), PaymentView::of,
                Payment::getCreatedAt, Payment::getId);
    }

    /** 200 when done, 202 when the bank has not confirmed yet and we are still working on it. */
    @PostMapping("/payments/{id}/capture")
    ResponseEntity<String> capture(@RequestHeader(Headers.MERCHANT_ID) UUID merchant, @PathVariable String id,
            @RequestHeader(name = Headers.IDEMPOTENCY_KEY, required = false) String key,
            @Valid @RequestBody(required = false) CaptureRequest body) {
        return idempotency.execute(merchant, key, "POST /payments/" + id + "/capture", body,
                () -> result(orchestrator.capture(id, merchant, body == null ? null : body.amount())));
    }

    @PostMapping("/payments/{id}/void")
    ResponseEntity<String> voidPayment(@RequestHeader(Headers.MERCHANT_ID) UUID merchant, @PathVariable String id,
            @RequestHeader(name = Headers.IDEMPOTENCY_KEY, required = false) String key) {
        return idempotency.execute(merchant, key, "POST /payments/" + id + "/void", null,
                () -> result(orchestrator.voidAuth(id, merchant, Actor.API)));
    }

    @PostMapping("/payments/{id}/refunds")
    ResponseEntity<String> refund(@RequestHeader(Headers.MERCHANT_ID) UUID merchant, @PathVariable String id,
            @RequestHeader(name = Headers.IDEMPOTENCY_KEY, required = false) String key,
            @Valid @RequestBody(required = false) RefundRequest body) {
        return idempotency.inTransaction(merchant, key, "POST /payments/" + id + "/refunds", body, 201,
                () -> refundService.create(merchant, id, body == null ? null : body.amount(),
                        body == null ? null : body.reason()));
    }

    @GetMapping("/payments/{id}/refunds")
    List<RefundView> refundsOf(@RequestHeader(Headers.MERCHANT_ID) UUID merchant, @PathVariable String id) {
        findPayment(merchant, id);
        return refunds.findByPaymentIdOrderByCreatedAt(id).stream().map(RefundView::of).toList();
    }

    @GetMapping("/refunds/{id}")
    RefundView refund(@RequestHeader(Headers.MERCHANT_ID) UUID merchant, @PathVariable String id) {
        return RefundView.of(refunds.findByIdAndMerchantId(id, merchant)
                .orElseThrow(() -> ApiException.notFound("refund")));
    }

    @GetMapping("/refunds")
    Page<RefundView> refunds(@RequestHeader(Headers.MERCHANT_ID) UUID merchant,
            @RequestParam(required = false) RefundStatus status, @RequestParam(required = false) Long from,
            @RequestParam(required = false) Long to, @RequestParam(required = false) String cursor,
            @RequestParam(required = false) Integer limit) {
        return Page.load(refunds, new Page.Filter(merchant, status, from, to, cursor, limit), RefundView::of,
                Refund::getCreatedAt, Refund::getId);
    }

    private Payment findPayment(UUID merchant, String id) {
        return payments.findByIdAndMerchantId(id, merchant).orElseThrow(() -> ApiException.notFound("payment"));
    }

    private static ResponseEntity<?> result(Payment p) {
        return ResponseEntity.status(p.getStatus() == PaymentStatus.AUTHORIZED ? 202 : 200).body(PaymentView.of(p));
    }
}
