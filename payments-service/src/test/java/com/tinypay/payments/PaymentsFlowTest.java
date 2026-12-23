package com.tinypay.payments;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.JsonNode;
import com.tinypay.common.Headers;
import com.tinypay.common.Hmac;
import com.tinypay.payments.bank.BankReply;
import com.tinypay.payments.bank.BankState;
import com.tinypay.payments.card.CardVault;
import com.tinypay.payments.inquiry.PendingPaymentResolver;
import com.tinypay.payments.merchant.MerchantClient;
import com.tinypay.payments.merchant.MerchantClient.Merchant;
import com.tinypay.payments.order.OrderService;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.kafka.KafkaContainer;

@Testcontainers
@ExtendWith(OutputCaptureExtension.class)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "tinypay.internal-token=internal", "management.tracing.enabled=false",
        "payments.jwt-secret=0123456789abcdef0123456789abcdef", "payments.fingerprint-key=fp",
        "payments.vault.encryption-key=AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=",
        "payments.bank.api-key=x", "payments.bank.callback-secret=callback", "payments.bank.timeout=100ms",
        "payments.inquiry.backoff=300ms", "payments.inquiry.poll-ms=200", "payments.risk.max-card-attempts=100000",
        "payments.risk.max-ip-attempts=100000"})
class PaymentsFlowTest {

    static final String GOOD = "4111111111111111";
    static final String DECLINED = "4000000000000002";
    static final Duration SOON = Duration.ofSeconds(20);

    @Container
    @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
            .withCopyToContainer(org.testcontainers.images.builder.Transferable.of("CREATE SCHEMA vault;"),
                    "/docker-entrypoint-initdb.d/vault.sql");

    @Container
    @ServiceConnection(name = "redis")
    static final GenericContainer<?> REDIS = new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);

    @Container
    @ServiceConnection
    static final KafkaContainer KAFKA = new KafkaContainer("apache/kafka:3.9.1");

    @DynamicPropertySource
    static void vault(DynamicPropertyRegistry registry) {
        registry.add("payments.vault.url", () -> POSTGRES.getJdbcUrl() + "&currentSchema=vault");
        registry.add("payments.vault.username", POSTGRES::getUsername);
        registry.add("payments.vault.password", POSTGRES::getPassword);
    }

    @TestConfiguration
    static class Config {
        @Bean
        @Primary
        FakeBank fakeBank() {
            return new FakeBank();
        }
    }

    @MockitoBean MerchantClient merchants;
    @Autowired FakeBank bank;
    @Autowired TestRestTemplate http;
    @Autowired JdbcClient jdbc;
    @Autowired CardVault vault;
    @Autowired PendingPaymentResolver resolver;
    @Autowired OrderService orderService;

    UUID merchant;

    @BeforeEach
    void newMerchant() {
        merchant = UUID.randomUUID();
        bank.reset();
        when(merchants.get(any())).thenAnswer(i -> new Merchant(i.getArgument(0), "Shop", "APPROVED", 10_000_000,
                200, 100, 0, 1800));
        when(merchants.ownerOfKey(anyString())).thenAnswer(i -> merchant);
        when(merchants.sign(any(), anyString())).thenAnswer(i -> "signed:" + i.getArgument(1));
    }

    // ---- idempotency

    @Test
    void fiftyParallelRequestsWithOneKeyCreateOneOrder() throws Exception {
        List<ResponseEntity<JsonNode>> replies = together(50, i -> post("/v1/orders", "same-key", order(5000)));
        List<String> ids = replies.stream().filter(r -> r.getStatusCode().value() == 201)
                .map(r -> r.getBody().get("id").asText()).distinct().toList();
        assertThat(ids).hasSize(1);
        assertThat(replies).allMatch(r -> r.getStatusCode().value() == 201 || r.getStatusCode().value() == 409);
        assertThat(count("SELECT count(*) FROM orders WHERE merchant_id = ?", merchant)).isEqualTo(1);
        var replay = post("/v1/orders", "same-key", order(5000));
        assertThat(replay.getBody().get("id").asText()).isEqualTo(ids.getFirst());
        assertThat(replay.getHeaders().getFirst("Idempotent-Replay")).isEqualTo("true");
    }

    @Test
    void idempotencyKeyRules() {
        assertThat(post("/v1/orders", null, order(5000)).getStatusCode().value()).isEqualTo(400);
        post("/v1/orders", "k", order(5000));
        assertThat(post("/v1/orders", "k", order(6000)).getStatusCode().value()).isEqualTo(422);
        var error = post("/v1/orders", "bad", order(90_000_000));
        assertThat(error.getStatusCode().value()).isEqualTo(400);
        var again = post("/v1/orders", "bad", order(90_000_000));
        assertThat(again.getStatusCode()).isEqualTo(error.getStatusCode());
        assertThat(again.getBody().at("/error/reason").asText()).isEqualTo("amount_too_large");
    }

    // ---- cards

    @Test
    void cardPaymentIsCapturedAndTheCardNumberStaysSecret(CapturedOutput log) {
        String order = newOrder(100_000, "AUTO");
        JsonNode paid = payCard(order, GOOD).getBody();
        assertThat(paid.get("state").asText()).isEqualTo("SUCCESS");
        String id = paid.get("payment_id").asText();
        assertThat(paid.get("signature").asText()).isEqualTo("signed:" + order + "|" + id);
        assertThat(paid.get("redirect_url").asText()).startsWith("https://shop.test/done?payment_id=" + id);

        JsonNode payment = get("/v1/payments/" + id);
        assertThat(payment.get("fee").asLong()).isEqualTo(2000);
        assertThat(payment.get("gst").asLong()).isEqualTo(360);
        assertThat(payment.at("/card/last4").asText()).isEqualTo("1111");
        assertThat(get("/v1/orders/" + order).get("status").asText()).isEqualTo("PAID");
        assertThat(payCard(order, GOOD).getStatusCode().value()).isEqualTo(409);

        String token = jdbc.sql("SELECT card_token FROM payments WHERE id = ?").param(id).query(String.class).single();
        assertThat(vault.detokenize(token)).isEqualTo(GOOD);
        org.slf4j.LoggerFactory.getLogger("leak").warn("oops {}", GOOD);
        assertThat(log.getAll()).contains("oops ************1111").doesNotContain(GOOD);
        assertThat(events(id)).containsExactly("payment.authorized", "payment.captured");
    }

    @Test
    void declinedCardCanBeFollowedByASuccess() {
        String order = newOrder(5000, "AUTO");
        assertThat(payCard(order, DECLINED).getBody().get("error_code").asText()).isEqualTo("INSUFFICIENT_FUNDS");
        assertThat(payCard(order, GOOD).getBody().get("state").asText()).isEqualTo("SUCCESS");
        assertThat(get("/v1/orders/" + order).get("attempts").asInt()).isEqualTo(2);
        assertThat(get("/v1/orders/" + order + "/payments")).hasSize(2);
    }

    @Test
    void timeoutAfterChargingEndsCapturedExactlyOnce() {
        String order = newOrder(5000, "AUTO");
        bank.failNext("authorize", FakeBank.Fault.LOST_REPLY);
        JsonNode reply = payCard(order, GOOD).getBody();
        assertThat(reply.get("state").asText()).isEqualTo("PROCESSING");
        var second = payCard(order, GOOD);
        assertThat(second.getStatusCode().value()).as("no second charge while unsure").isIn(409);
        String id = reply.get("payment_id").asText();
        awaitStatus(id, "CAPTURED");
        assertThat(events(id)).containsExactly("payment.authorized", "payment.captured");
        assertThat(bank.authorizations).hasValue(1);
    }

    @Test
    void lostCaptureReplyIsFinishedByTheInquiryJob() {
        String order = newOrder(5000, "AUTO");
        bank.failNext("capture", FakeBank.Fault.LOST_REQUEST);
        String id = payCard(order, GOOD).getBody().get("payment_id").asText();
        assertThat(status(id)).isEqualTo("AUTHORIZED");
        awaitStatus(id, "CAPTURED");
    }

    @Test
    void unreachableBankFailsSafelyAndCanBeRetried() {
        String order = newOrder(5000, "AUTO");
        bank.failNext("authorize", FakeBank.Fault.UNAVAILABLE);
        assertThat(payCard(order, GOOD).getBody().get("error_code").asText()).isEqualTo("BANK_UNAVAILABLE");
        assertThat(payCard(order, GOOD).getBody().get("state").asText()).isEqualTo("SUCCESS");
    }

    @Test
    void parallelAttemptsOnOneOrderChargeOnce() throws Exception {
        String order = newOrder(5000, "AUTO");
        String token = checkoutToken(order);
        var replies = together(20, i -> payCardWith(token, GOOD));
        assertThat(replies.stream().filter(r -> r.getStatusCode().value() == 200)).hasSize(1);
        assertThat(bank.authorizations).hasValue(1);
    }

    @Test
    void crashBetweenCreateAndReplyIsRecovered() {
        String order = newOrder(5000, "AUTO");
        String id = payCard(order, DECLINED).getBody().get("payment_id").asText();
        String reference = jdbc.sql("SELECT bank_reference FROM payments WHERE id = ?").param(id)
                .query(String.class).single();
        bank.books.put(reference, new BankReply(BankState.AUTHORIZED, "B1", null));
        jdbc.sql("UPDATE payments SET status = 'CREATED', created_at = now() - interval '2 minutes' WHERE id = ?")
                .param(id).update();
        awaitStatus(id, "CAPTURED");
    }

    // ---- manual capture

    @Test
    void manualCaptureAndVoid() {
        String id = payCard(newOrder(5000, "MANUAL"), GOOD).getBody().get("payment_id").asText();
        assertThat(status(id)).isEqualTo("AUTHORIZED");
        assertThat(post("/v1/payments/" + id + "/capture", "c1", Map.of("amount", 4000)).getStatusCode().value())
                .isEqualTo(400);
        assertThat(post("/v1/payments/" + id + "/capture", "c2", Map.of("amount", 5000)).getBody().get("status")
                .asText()).isEqualTo("CAPTURED");
        assertThat(post("/v1/payments/" + id + "/void", "v1", null).getStatusCode().value()).isEqualTo(409);

        String other = payCard(newOrder(5000, "MANUAL"), GOOD).getBody().get("payment_id").asText();
        assertThat(post("/v1/payments/" + other + "/void", "v2", null).getBody().get("status").asText())
                .isEqualTo("VOIDED");
        assertThat(post("/v1/payments/" + other + "/capture", "c3", null).getStatusCode().value()).isEqualTo(409);
    }

    @Test
    void oldHoldsAreReleasedAndUnpaidOrdersExpire() {
        String id = payCard(newOrder(5000, "MANUAL"), GOOD).getBody().get("payment_id").asText();
        jdbc.sql("UPDATE payments SET authorized_at = now() - interval '6 days' WHERE id = ?").param(id).update();
        resolver.releaseExpiredHolds();
        awaitStatus(id, "VOIDED");

        String unpaid = newOrder(5000, "AUTO");
        jdbc.sql("UPDATE orders SET expires_at = now() - interval '1 minute' WHERE id = ?").param(unpaid).update();
        assertThat(payCard(unpaid, GOOD).getStatusCode().value()).isEqualTo(409);
        orderService.expireOverdue();
        assertThat(get("/v1/orders/" + unpaid).get("status").asText()).isEqualTo("EXPIRED");
    }

    // ---- refunds

    @Test
    void concurrentFullRefundsOnlyOneWins() throws Exception {
        String id = captured(5000);
        var replies = together(10, i -> post("/v1/payments/" + id + "/refunds", "r" + i, Map.of("amount", 5000)));
        assertThat(replies.stream().filter(r -> r.getStatusCode().value() == 201)).hasSize(1);
        awaitStatus(id, "REFUNDED");
        assertThat(count("SELECT sum(amount) FROM refunds WHERE payment_id = ?", id)).isEqualTo(5000);
    }

    @Test
    void partialRefundsCannotExceedTheCapturedAmount() throws Exception {
        String id = captured(5000);
        var replies = together(8, i -> post("/v1/payments/" + id + "/refunds", "p" + i, Map.of("amount", 1500)));
        assertThat(replies.stream().filter(r -> r.getStatusCode().value() == 201)).hasSize(3);
        awaitStatus(id, "PARTIALLY_REFUNDED");
        assertThat(post("/v1/payments/" + id + "/refunds", "rest", null).getBody().get("amount").asLong())
                .isEqualTo(500);
        awaitStatus(id, "REFUNDED");
    }

    @Test
    void refundSurvivesALostRequestAndAFailureReleasesTheAmount() {
        String id = captured(5000);
        bank.failNext("refund", FakeBank.Fault.LOST_REQUEST);
        String refund = post("/v1/payments/" + id + "/refunds", "a", Map.of("amount", 2000)).getBody().get("id")
                .asText();
        await().atMost(SOON).until(() -> "PROCESSED".equals(get("/v1/refunds/" + refund).get("status").asText()));

        bank.declineNext.add("refund");
        String failed = post("/v1/payments/" + id + "/refunds", "b", Map.of("amount", 3000)).getBody().get("id")
                .asText();
        await().atMost(SOON).until(() -> "FAILED".equals(get("/v1/refunds/" + failed).get("status").asText()));
        assertThat(get("/v1/payments/" + id).get("amount_refunded").asLong()).isEqualTo(2000);
    }

    // ---- UPI

    @Test
    void upiCallbackMustBeSignedAndIsAppliedOnce() {
        JsonNode reply = payUpi(newOrder(5000, "AUTO"), "success@okmock");
        assertThat(reply.get("state").asText()).isEqualTo("PROCESSING");
        String id = reply.get("payment_id").asText();
        String reference = jdbc.sql("SELECT bank_reference FROM payments WHERE id = ?").param(id)
                .query(String.class).single();
        String body = "{\"reference\":\"" + reference + "\",\"amount\":5000,\"status\":\"CAPTURED\","
                + "\"bank_txn_id\":\"B9\",\"error_code\":null}";
        long now = Instant.now().getEpochSecond();
        assertThat(callback(body, now, "forged")).isEqualTo(401);
        assertThat(callback(body, now - 3600, Hmac.sha256Hex("callback", (now - 3600) + "." + body))).isEqualTo(401);
        assertThat(status(id)).isEqualTo("PENDING");
        String signature = Hmac.sha256Hex("callback", now + "." + body);
        assertThat(callback(body, now, signature)).isEqualTo(204);
        assertThat(callback(body, now, signature)).isEqualTo(204);
        assertThat(status(id)).isEqualTo("CAPTURED");
        assertThat(events(id)).containsExactly("payment.captured");
        assertThat(get("/v1/payments/" + id).get("fee").asLong()).as("UPI has its own rate").isEqualTo(50);
    }

    @Test
    void upiWithoutACallbackIsSettledByInquiry() {
        String id = payUpi(newOrder(5000, "AUTO"), "timeout@okmock").get("payment_id").asText();
        String reference = jdbc.sql("SELECT bank_reference FROM payments WHERE id = ?").param(id)
                .query(String.class).single();
        bank.books.put(reference, new BankReply(BankState.FAILED, "B1", "EXPIRED"));
        awaitStatus(id, "FAILED");
        assertThat(events(id)).containsExactly("payment.failed");
    }

    // ---- risk, reconciliation, listing

    @Test
    void riskRulesRejectBigAmountsAndBlockedCards() {
        assertThat(payCard(newOrder(20_000_000, "AUTO"), GOOD).getBody().get("error_code").asText())
                .isEqualTo("RISK_REJECTED");
        assertThat(bank.authorizations).as("the bank is never asked").hasValue(0);

        String id = captured(5000);
        call(HttpMethod.POST, "/admin/blocklist", null, null, Map.of("payment_id", id));
        JsonNode blocked = payCard(newOrder(5000, "AUTO"), GOOD).getBody();
        assertThat(blocked.get("error_code").asText()).isEqualTo("RISK_REJECTED");
        assertThat(get("/dashboard/payments/" + blocked.get("payment_id").asText() + "/detail").get("risk_reasons")
                .toString()).contains("blocked card");
        jdbc.sql("DELETE FROM blocked_cards").update();
    }

    @Test
    void reconciliationClosesAPaymentTheBankNeverSaw() {
        bank.failNext("authorize", FakeBank.Fault.LOST_REQUEST);
        String id = payCard(newOrder(5000, "AUTO"), GOOD).getBody().get("payment_id").asText();
        LocalDate today = LocalDate.now(ZoneId.of("Asia/Kolkata"));
        JsonNode mine = null;
        for (JsonNode t : get("/internal/transactions?date=" + today)) {
            if (t.get("id").asText().equals(id)) {
                mine = t;
            }
        }
        assertThat(mine.get("status").asText()).isEqualTo("PENDING");
        call(HttpMethod.POST, "/internal/transactions/" + mine.get("reference").asText() + "/resolve", null, null,
                Map.of("state", "NOT_FOUND"));
        assertThat(status(id)).isEqualTo("FAILED");
    }

    @Test
    void listingUsesACursorAndNeverShowsOtherMerchants() {
        for (int i = 0; i < 5; i++) {
            newOrder(5000 + i, "AUTO");
        }
        List<String> seen = new ArrayList<>();
        String cursor = null;
        do {
            JsonNode page = get("/v1/orders?limit=2" + (cursor == null ? "" : "&cursor=" + cursor));
            page.get("items").forEach(o -> seen.add(o.get("id").asText()));
            cursor = page.get("next_cursor").asText(null);
        } while (cursor != null);
        assertThat(seen).hasSize(5).doesNotHaveDuplicates();

        String mine = seen.getFirst();
        merchant = UUID.randomUUID();
        assertThat(call(HttpMethod.GET, "/v1/orders/" + mine, merchant, null, null).getStatusCode().value())
                .isEqualTo(404);
        assertThat(get("/v1/orders").get("items")).isEmpty();
    }

    // ---- helpers

    private interface Numbered<T> {
        T run(int i);
    }

    private static <T> List<T> together(int n, Numbered<T> work) throws Exception {
        CountDownLatch start = new CountDownLatch(1);
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<T>> futures = new ArrayList<>();
            for (int i = 0; i < n; i++) {
                int index = i;
                futures.add(pool.submit((Callable<T>) () -> {
                    start.await();
                    return work.run(index);
                }));
            }
            start.countDown();
            List<T> results = new ArrayList<>();
            for (Future<T> f : futures) {
                results.add(f.get());
            }
            return results;
        }
    }

    private static Map<String, Object> order(long amount) {
        return Map.of("amount", amount, "currency", "INR");
    }

    private String newOrder(long amount, String mode) {
        Map<String, Object> body = new HashMap<>(order(amount));
        body.put("capture_mode", mode);
        body.put("callback_url", "https://shop.test/done");
        return post("/v1/orders", UUID.randomUUID().toString(), body).getBody().get("id").asText();
    }

    private String captured(long amount) {
        String id = payCard(newOrder(amount, "AUTO"), GOOD).getBody().get("payment_id").asText();
        assertThat(status(id)).isEqualTo("CAPTURED");
        return id;
    }

    private String checkoutToken(String order) {
        return call(HttpMethod.POST, "/checkout/api/session", null, null, Map.of("order_id", order, "key_id", "k"))
                .getBody().get("token").asText();
    }

    private ResponseEntity<JsonNode> payCard(String order, String pan) {
        return payCardWith(checkoutToken(order), pan);
    }

    private ResponseEntity<JsonNode> payCardWith(String token, String pan) {
        return checkout("/checkout/api/pay/card", token,
                Map.of("number", pan, "exp_month", 12, "exp_year", 2035, "cvv", "123"));
    }

    private JsonNode payUpi(String order, String vpa) {
        return checkout("/checkout/api/pay/upi", checkoutToken(order), Map.of("vpa", vpa)).getBody();
    }

    private ResponseEntity<JsonNode> checkout(String path, String token, Object body) {
        HttpHeaders headers = headers();
        headers.setBearerAuth(token);
        return http.exchange(path, HttpMethod.POST, new HttpEntity<>(body, headers), JsonNode.class);
    }

    private int callback(String body, long timestamp, String signature) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(org.springframework.http.MediaType.APPLICATION_JSON);
        headers.set("X-Bank-Timestamp", Long.toString(timestamp));
        headers.set("X-Bank-Signature", signature);
        return http.exchange("/internal/bank/upi-callback", HttpMethod.POST, new HttpEntity<>(body, headers),
                String.class).getStatusCode().value();
    }

    private void awaitStatus(String id, String status) {
        await().atMost(SOON).untilAsserted(() -> assertThat(status(id)).isEqualTo(status));
    }

    private String status(String id) {
        return jdbc.sql("SELECT status FROM payments WHERE id = ?").param(id).query(String.class).single();
    }

    private List<String> events(String key) {
        return jdbc.sql("SELECT topic FROM outbox WHERE event_key = ? ORDER BY id").param(key).query(String.class)
                .list();
    }

    private long count(String sql, Object param) {
        return jdbc.sql(sql).param(param).query(Long.class).single();
    }

    private JsonNode get(String path) {
        return call(HttpMethod.GET, path, merchant, null, null).getBody();
    }

    private ResponseEntity<JsonNode> post(String path, String key, Object body) {
        return call(HttpMethod.POST, path, merchant, key, body);
    }

    private ResponseEntity<JsonNode> call(HttpMethod method, String path, UUID merchantId, String key, Object body) {
        HttpHeaders headers = headers();
        if (merchantId != null) {
            headers.set(Headers.MERCHANT_ID, merchantId.toString());
        }
        if (key != null) {
            headers.set(Headers.IDEMPOTENCY_KEY, key);
        }
        return http.exchange(path, method, new HttpEntity<>(body, headers), JsonNode.class);
    }

    private static HttpHeaders headers() {
        HttpHeaders headers = new HttpHeaders();
        headers.set(Headers.INTERNAL_TOKEN, "internal");
        return headers;
    }
}
