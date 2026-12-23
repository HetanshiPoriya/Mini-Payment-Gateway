package com.tinypay.mockbank;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.HttpServer;
import com.tinypay.common.Headers;
import com.tinypay.common.Hmac;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "INTERNAL_TOKEN=not-for-the-bank", "BANK_API_KEY=bank-key", "bank.callback-secret=callback-secret", "bank.timeout-hold=1s",
        "bank.upi-min-delay=200ms", "bank.upi-max-delay=400ms", "management.tracing.enabled=false"})
class MockBankTest {

    @Container
    @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine");

    static final List<String[]> CALLBACKS = new CopyOnWriteArrayList<>();

    @DynamicPropertySource
    static void callbackServer(DynamicPropertyRegistry registry) throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            CALLBACKS.add(new String[] {
                    new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8),
                    exchange.getRequestHeaders().getFirst("X-Bank-Timestamp"),
                    exchange.getRequestHeaders().getFirst("X-Bank-Signature")});
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });
        server.start();
        registry.add("bank.callback-url", () -> "http://127.0.0.1:" + server.getAddress().getPort() + "/");
    }

    @Autowired TestRestTemplate http;
    @Autowired Chaos chaos;

    @AfterEach
    void calm() {
        chaos.update(new Chaos.Settings(0, 0, 0));
    }

    @Test
    void testCardsHaveFixedOutcomes() {
        assertThat(authorize("A1", "4111111111111111").get("status").asText()).isEqualTo("AUTHORIZED");
        assertThat(authorize("A2", "4000000000000002").get("error_code").asText()).isEqualTo("INSUFFICIENT_FUNDS");
        assertThat(authorize("A3", "4000000000000069").get("error_code").asText()).isEqualTo("EXPIRED_CARD");
        long start = System.nanoTime();
        assertThat(authorize("A4", "4000000000000119").get("status").asText()).isEqualTo("AUTHORIZED");
        assertThat(Duration.ofNanos(System.nanoTime() - start)).as("the reply comes late").isGreaterThan(
                Duration.ofMillis(900));
    }

    @Test
    void repeatedReferenceReturnsTheFirstResult() {
        JsonNode first = authorize("B1", "4111111111111111");
        JsonNode again = authorize("B1", "4000000000000002");
        assertThat(again).isEqualTo(first);
        capture("B1");
        assertThat(capture("B1").get("status").asText()).isEqualTo("CAPTURED");
    }

    @Test
    void refundsCannotExceedTheCapturedAmount() {
        String txn = authorize("C1", "4111111111111111").get("bank_txn_id").asText();
        assertThat(refund("CR0", txn, 100).get("status").asText()).as("not captured yet").isEqualTo("FAILED");
        capture("C1");
        assertThat(refund("CR1", txn, 600).get("status").asText()).isEqualTo("PROCESSED");
        assertThat(refund("CR1", txn, 600).get("status").asText()).as("repeat is harmless").isEqualTo("PROCESSED");
        assertThat(refund("CR2", txn, 500).get("status").asText()).isEqualTo("FAILED");
        assertThat(refund("CR3", txn, 400).get("status").asText()).isEqualTo("PROCESSED");
    }

    @Test
    void voidReleasesTheHoldAndBlocksCapture() {
        authorize("D1", "4111111111111111");
        assertThat(post("/bank/card/void", Map.of("reference", "D1")).getBody().get("status").asText())
                .isEqualTo("VOIDED");
        assertThat(capture("D1").get("status").asText()).isEqualTo("VOIDED");
    }

    @Test
    void upiDecisionsArriveAsSignedCallbacks() {
        collect("U1", "success@okmock", 60);
        collect("U2", "failure@okmock", 60);
        collect("U3", "timeout@okmock", 1);
        await().atMost(Duration.ofSeconds(10)).until(() -> CALLBACKS.size() >= 2);
        for (String[] c : CALLBACKS) {
            assertThat(Hmac.verify("callback-secret", c[1] + "." + c[0], c[2])).isTrue();
        }
        assertThat(status("U1").get("status").asText()).isEqualTo("CAPTURED");
        assertThat(status("U2").get("status").asText()).isEqualTo("FAILED");
        await().atMost(Duration.ofSeconds(5)).until(() -> "EXPIRED".equals(status("U3").get("error_code").asText()));
        assertThat(CALLBACKS).as("an expired request sends no callback").hasSize(2);
    }

    @Test
    void reportListsTheDaysTransactions() {
        authorize("R1", "4111111111111111");
        LocalDate today = LocalDate.now(ZoneId.of("Asia/Kolkata"));
        String csv = http.exchange("/bank/reports/" + today, HttpMethod.GET, new HttpEntity<>(headers()), String.class)
                .getBody();
        assertThat(csv).startsWith("our_reference,bank_reference,type,amount,status\n").contains("R1,BNK");
        assertThat(http.exchange("/bank/reports/" + today.minusDays(1), HttpMethod.GET, new HttpEntity<>(headers()),
                String.class).getBody()).doesNotContain("R1");
    }

    @Test
    void failuresAreRefusedBeforeProcessing() {
        chaos.update(new Chaos.Settings(1, 0, 0));
        assertThat(post("/bank/card/authorize", card("F1", "4111111111111111")).getStatusCode().value())
                .isEqualTo(503);
        assertThat(http.exchange("/bank/transactions/F1", HttpMethod.GET, new HttpEntity<>(headers()), JsonNode.class)
                .getStatusCode().value()).isEqualTo(404);
    }

    private JsonNode authorize(String ref, String pan) {
        return post("/bank/card/authorize", card(ref, pan)).getBody();
    }

    private static Map<String, Object> card(String ref, String pan) {
        return Map.of("reference", ref, "amount", 1000, "pan", pan, "cvv", "123", "expiry", "12/2030");
    }

    private JsonNode capture(String ref) {
        return post("/bank/card/capture", Map.of("reference", ref, "amount", 1000)).getBody();
    }

    private JsonNode refund(String ref, String txn, long amount) {
        return post("/bank/refunds", Map.of("refund_reference", ref, "bank_txn_id", txn, "amount", amount)).getBody();
    }

    private void collect(String ref, String vpa, int expiry) {
        assertThat(post("/bank/upi/collect", Map.of("reference", ref, "amount", 1000, "vpa", vpa,
                "expires_in_seconds", expiry)).getBody().get("status").asText()).isEqualTo("PENDING");
    }

    private JsonNode status(String ref) {
        return http.exchange("/bank/transactions/" + ref, HttpMethod.GET, new HttpEntity<>(headers()), JsonNode.class)
                .getBody();
    }

    private ResponseEntity<JsonNode> post(String path, Object body) {
        return http.exchange(path, HttpMethod.POST, new HttpEntity<>(body, headers()), JsonNode.class);
    }

    private static HttpHeaders headers() {
        HttpHeaders headers = new HttpHeaders();
        headers.set(Headers.INTERNAL_TOKEN, "bank-key");
        return headers;
    }
}
