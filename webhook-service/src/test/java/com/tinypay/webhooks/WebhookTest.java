package com.tinypay.webhooks;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import com.tinypay.common.Hmac;
import com.tinypay.common.events.Event;
import com.tinypay.webhooks.EndpointClient.Endpoint;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/** Feeds the listener directly, so no Kafka broker is needed; delivery is real HTTP. */
@Testcontainers
@SpringBootTest(properties = {"tinypay.internal-token=x", "tinypay.private-hosts=localhost",
        "management.tracing.enabled=false", "spring.kafka.listener.auto-startup=false",
        "spring.kafka.admin.auto-create=false", "webhooks.backoff=300ms,300ms,300ms", "webhooks.timeout=1s"})
class WebhookTest {

    static final Duration SOON = Duration.ofSeconds(15);

    @Container
    @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine");

    record Received(String path, String body, String eventId, String timestamp, String signature) {}

    @MockitoBean EndpointClient endpoints;
    @Autowired EventListener listener;
    @Autowired DeliveryController controller;
    @Autowired JdbcClient jdbc;
    @Autowired ObjectMapper json;

    final List<Received> received = new CopyOnWriteArrayList<>();
    volatile int reply = 200;
    HttpServer server;
    UUID merchant;

    @BeforeEach
    void start() throws Exception {
        merchant = UUID.randomUUID();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            received.add(new Received(path,
                    new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8),
                    exchange.getRequestHeaders().getFirst("X-TinyPay-Event-Id"),
                    exchange.getRequestHeaders().getFirst("X-TinyPay-Timestamp"),
                    exchange.getRequestHeaders().getFirst("X-TinyPay-Signature")));
            if (path.equals("/slow")) {
                try {
                    Thread.sleep(3000);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            exchange.sendResponseHeaders(reply, -1);
            exchange.close();
        });
        server.start();
        when(endpoints.of(any())).thenReturn(List.of());
        subscribe(merchant, "/hook", "payment.captured");
    }

    @AfterEach
    void stop() {
        server.stop(0);
        jdbc.sql("DELETE FROM webhook_deliveries").update();
    }

    @Test
    void deliversASignedEventOnceEvenIfTheEventRepeats() throws Exception {
        String message = event(merchant, "payment.captured");
        listener.on(message);
        listener.on(message);
        listener.on(event(merchant, "payment.failed")); // not subscribed
        await().atMost(SOON).until(() -> "DELIVERED".equals(status()));
        Thread.sleep(700);
        assertThat(received).hasSize(1);
        Received r = received.getFirst();
        assertThat(Hmac.verify("whsec", r.timestamp() + "." + r.body(), r.signature())).isTrue();
        assertThat(json.readTree(r.body()).get("id").asText()).isEqualTo(r.eventId());
    }

    @Test
    void retriesUntilTheEndpointRecovers() throws Exception {
        reply = 500;
        listener.on(event(merchant, "payment.captured"));
        await().atMost(SOON).until(() -> received.size() >= 2);
        reply = 200;
        await().atMost(SOON).until(() -> "DELIVERED".equals(status()));
        assertThat(received.stream().map(Received::eventId).distinct()).hasSize(1);
    }

    @Test
    void givesUpAfterTheLastAttemptAndCanBeRedelivered() throws Exception {
        reply = 302; // redirects are not followed and do not count as success
        listener.on(event(merchant, "payment.captured"));
        await().atMost(SOON).until(() -> "FAILED".equals(status()));
        assertThat(received).hasSize(4);
        reply = 200;
        controller.redeliver(merchant, controller.latest(merchant).getFirst().id());
        await().atMost(SOON).until(() -> "DELIVERED".equals(status()));
    }

    @Test
    void aSlowMerchantDoesNotDelayOthers() throws Exception {
        UUID slow = UUID.randomUUID();
        subscribe(slow, "/slow", "payment.captured");
        for (int i = 0; i < 80; i++) {
            listener.on(event(slow, "payment.captured"));
        }
        long start = System.nanoTime();
        listener.on(event(merchant, "payment.captured"));
        await().atMost(SOON).until(() -> "DELIVERED".equals(status()));
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(3));
    }

    @Test
    void neverCallsInternalAddresses() throws Exception {
        when(endpoints.of(merchant)).thenReturn(List.of(new Endpoint(UUID.randomUUID(),
                "http://127.0.0.1:" + server.getAddress().getPort() + "/hook", List.of("payment.captured"), "whsec")));
        listener.on(event(merchant, "payment.captured"));
        await().atMost(SOON).until(() -> "FAILED".equals(status()));
        assertThat(received).isEmpty();
        assertThat(controller.latest(merchant).getFirst().lastError()).contains("private or internal");
    }

    @Test
    void backoffGrowsWithALittleJitter() {
        List<Duration> backoff = List.of(Duration.ofMinutes(1), Duration.ofMinutes(5), Duration.ofHours(24));
        for (int i = 0; i < 100; i++) {
            assertThat(DeliveryWorker.nextDelay(backoff, 1)).isBetween(Duration.ofSeconds(60), Duration.ofSeconds(66));
            assertThat(DeliveryWorker.nextDelay(backoff, 3)).isBetween(Duration.ofHours(24), Duration.ofMinutes(1585));
        }
    }

    private void subscribe(UUID who, String path, String event) {
        when(endpoints.of(who)).thenReturn(List.of(new Endpoint(UUID.randomUUID(),
                "http://localhost:" + server.getAddress().getPort() + path, List.of(event), "whsec")));
    }

    private String event(UUID who, String type) throws Exception {
        return json.writeValueAsString(new Event("evt_" + UUID.randomUUID().toString().substring(0, 20), type, 1, who,
                json.valueToTree(Map.of("payment", Map.of("id", "pay_1")))));
    }

    private String status() {
        return controller.latest(merchant).stream().findFirst().map(DeliveryController.View::status).orElse(null);
    }
}
