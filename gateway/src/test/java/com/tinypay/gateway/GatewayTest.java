package com.tinypay.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import com.sun.net.httpserver.HttpServer;
import com.tinypay.common.Headers;
import com.tinypay.common.Tokens;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/** One stub server plays every service behind the gateway and records what reaches it. */
@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "tinypay.internal-token=internal", "gateway.jwt-secret=" + GatewayTest.JWT_SECRET, "management.server.port=0",
        "gateway.key-requests-per-minute=30", "management.tracing.enabled=false"})
class GatewayTest {

    static final String JWT_SECRET = "0123456789abcdef0123456789abcdef";

    @Container
    @ServiceConnection(name = "redis")
    static final GenericContainer<?> REDIS = new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);

    record Seen(String path, String merchant, String role, String token, String authorization, String requestId) {}

    static final List<Seen> SEEN = new CopyOnWriteArrayList<>();

    static final AtomicInteger VERIFIED = new AtomicInteger();

    @DynamicPropertySource
    static void backend(DynamicPropertyRegistry registry) throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.createContext("/", exchange -> {
            var h = exchange.getRequestHeaders();
            String path = exchange.getRequestURI().getRawPath();
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            int status = 200;
            String reply = "{}";
            if (path.equals("/internal/keys/verify")) {
                VERIFIED.incrementAndGet();
                try {
                    Thread.sleep(300); // the real check is slow as well
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                status = body.contains("\"good\"") ? 200 : 401;
                reply = "{\"merchant_id\":\"m-1\"}";
            } else {
                SEEN.add(new Seen(path, h.getFirst(Headers.MERCHANT_ID), h.getFirst(Headers.ROLE),
                        h.getFirst(Headers.INTERNAL_TOKEN), h.getFirst("Authorization"),
                        h.getFirst(Headers.REQUEST_ID)));
            }
            byte[] bytes = reply.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
        for (String name : List.of("MERCHANT", "PAYMENTS", "LEDGER", "WEBHOOK", "SETTLEMENT")) {
            registry.add(name + "_SERVICE_URL", () -> "http://127.0.0.1:" + server.getAddress().getPort());
        }
    }

    @LocalServerPort int port;
    final HttpClient http = HttpClient.newHttpClient();

    @BeforeEach
    void clear() {
        SEEN.clear();
    }

    @Test
    void validKeyBecomesATrustedMerchantHeader() throws Exception {
        var reply = get("/v1/orders", "Authorization", key("tp_a", "good"), Headers.MERCHANT_ID, "someone-else",
                Headers.ROLE, "ADMIN", Headers.INTERNAL_TOKEN, "guess");
        assertThat(reply.statusCode()).isEqualTo(200);
        Seen seen = SEEN.getFirst();
        assertThat(seen.merchant()).isEqualTo("m-1");
        assertThat(seen.role()).isNull();
        assertThat(seen.token()).isEqualTo("internal");
        assertThat(seen.authorization()).as("the secret goes no further").isNull();
        assertThat(seen.requestId()).startsWith("req_");
    }

    @Test
    void homePageLeadsToTheDashboard() throws Exception {
        var reply = get("/");
        assertThat(reply.statusCode()).isEqualTo(302);
        assertThat(reply.headers().firstValue("Location")).contains("/app/index.html");
    }

    @Test
    void badOrMissingKeysAreRefused() throws Exception {
        assertThat(get("/v1/orders").statusCode()).isEqualTo(401);
        assertThat(get("/v1/orders", "Authorization", key("tp_a", "bad")).statusCode()).isEqualTo(401);
        assertThat(get("/v1/orders", "Authorization", "Basic !!!").body()).contains("invalid_api_key", "request_id");
        assertThat(SEEN).isEmpty();
    }

    @Test
    void dashboardNeedsALoginAndAdminNeedsTheRole() throws Exception {
        assertThat(get("/dashboard/stats").statusCode()).isEqualTo(401);
        assertThat(get("/dashboard/stats", "Authorization", login("MERCHANT")).statusCode()).isEqualTo(200);
        assertThat(SEEN.getFirst().merchant()).isEqualTo("m-9");
        assertThat(get("/admin/recon", "Authorization", login("MERCHANT")).statusCode()).isEqualTo(403);
        assertThat(get("/admin/recon", "Authorization", login("ADMIN")).statusCode()).isEqualTo(200);
        String checkout = new Tokens(JWT_SECRET).issue(Tokens.CHECKOUT, "order_1", Map.of("role", "ADMIN"),
                Duration.ofMinutes(1));
        assertThat(get("/admin/recon", "Authorization", "Bearer " + checkout).statusCode()).isEqualTo(401);
    }

    @ParameterizedTest
    @ValueSource(strings = {"/internal/merchants/x", "/v1/%2e%2e/internal/transactions", "/checkout/..%2finternal/x",
            "/checkout/..;/internal/x", "/checkout//internal", "/app/%2e%2e/internal/x", "/actuator/prometheus"})
    void internalPathsCannotBeReached(String path) throws Exception {
        assertThat(get(path, "Authorization", key("tp_a", "good")).statusCode()).isIn(400, 404);
        assertThat(SEEN).isEmpty();
    }

    @Test
    void eachKeyHasAMinuteLimit() throws Exception {
        int refused = 0;
        for (int i = 0; i < 70; i++) { // enough even if the minute changes half way
            var reply = get("/v1/orders", "Authorization", key("tp_busy", "good"));
            if (reply.statusCode() == 429) {
                refused++;
                assertThat(reply.headers().firstValue("Retry-After")).contains("60");
            }
        }
        assertThat(refused).isBetween(10, 40);
        assertThat(get("/v1/orders", "Authorization", key("tp_quiet", "good")).statusCode()).isEqualTo(200);
    }

    @Test
    void requestsArrivingTogetherShareOneKeyCheck() {
        int before = VERIFIED.get();
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/v1/orders"))
                .header("Authorization", key("tp_rush", "good")).build();
        var replies = java.util.stream.IntStream.range(0, 25)
                .mapToObj(i -> http.sendAsync(request, HttpResponse.BodyHandlers.ofString())).toList();
        replies.forEach(r -> assertThat(r.join().statusCode()).isEqualTo(200));
        // The stub never fills the cache, so a straggler may start a second check, but not 25 of them.
        assertThat(VERIFIED.get() - before).isLessThanOrEqualTo(3);
    }

    private HttpResponse<String> get(String path, String... headers) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path));
        if (headers.length > 0) {
            request.headers(headers);
        }
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static String key(String id, String secret) {
        return "Basic " + Base64.getEncoder().encodeToString((id + ":" + secret).getBytes(StandardCharsets.UTF_8));
    }

    private static String login(String role) {
        return "Bearer " + new Tokens(JWT_SECRET).issue(Tokens.DASHBOARD, "m-9", Map.of("role", role),
                Duration.ofMinutes(1));
    }
}
