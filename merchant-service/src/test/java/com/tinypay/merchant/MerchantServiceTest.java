package com.tinypay.merchant;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.tinypay.common.Headers;
import com.tinypay.common.Hmac;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "tinypay.internal-token=test-internal", "management.tracing.enabled=false",
        "merchant.jwt-secret=0123456789abcdef0123456789abcdef",
        "merchant.encryption-key=AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=",
        "merchant.admin-email=admin@tinypay.test", "merchant.admin-password=admin-password"})
class MerchantServiceTest {

    @Container
    @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine");

    @Container
    @ServiceConnection(name = "redis")
    static final GenericContainer<?> REDIS = new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);

    @Autowired TestRestTemplate http;
    @Autowired StringRedisTemplate redis;
    @Autowired JdbcClient jdbc;

    @Test
    void signupLoginAndRefreshRotation() {
        signup("login@shop.test");
        assertThat(call(HttpMethod.POST, "/dashboard/auth/signup", null, signupBody("LOGIN@shop.test"))
                .getStatusCode().value()).isEqualTo(409);
        assertThat(call(HttpMethod.POST, "/dashboard/auth/login", null,
                Map.of("email", "login@shop.test", "password", "wrong-password")).getStatusCode().value())
                .isEqualTo(401);

        var login = call(HttpMethod.POST, "/dashboard/auth/login", null,
                Map.of("email", "login@shop.test", "password", "correct-horse"));
        assertThat(login.getBody().get("access_token").asText()).isNotBlank();
        String cookie = login.getHeaders().getFirst(HttpHeaders.SET_COOKIE);
        assertThat(cookie).contains("HttpOnly", "SameSite=Strict");

        HttpHeaders headers = new HttpHeaders();
        headers.set(Headers.INTERNAL_TOKEN, "test-internal");
        headers.set(HttpHeaders.COOKIE, cookie.split(";")[0]);
        var request = new HttpEntity<>(headers);
        assertThat(http.exchange("/dashboard/auth/refresh", HttpMethod.POST, request, JsonNode.class)
                .getStatusCode().value()).isEqualTo(200);
        assertThat(http.exchange("/dashboard/auth/refresh", HttpMethod.POST, request, JsonNode.class)
                .getStatusCode().value()).as("a refresh token works once").isEqualTo(401);
    }

    @Test
    void apiKeyLifecycle() {
        UUID merchant = signup("keys@shop.test");
        JsonNode key = call(HttpMethod.POST, "/dashboard/api-keys", merchant, null).getBody();
        String id = key.get("key_id").asText();
        String secret = key.get("key_secret").asText();
        assertThat(jdbc.sql("SELECT secret_hash FROM api_keys WHERE key_id = ?").param(id).query(String.class).single())
                .startsWith("$2").doesNotContain(secret);

        assertThat(verify(id, secret)).isEqualTo(200);
        assertThat(verify(id, "wrong")).isEqualTo(401);
        String cacheKey = "auth:key:" + id + ":" + Hmac.hash(secret);
        assertThat(redis.opsForValue().get(cacheKey)).isEqualTo(merchant.toString());

        JsonNode rotated = call(HttpMethod.POST, "/dashboard/api-keys/" + id + "/rotate", merchant, null).getBody();
        assertThat(verify(id, secret)).as("the old key keeps working during the grace period").isEqualTo(200);
        assertThat(verify(rotated.get("key_id").asText(), rotated.get("key_secret").asText())).isEqualTo(200);

        call(HttpMethod.POST, "/dashboard/api-keys/" + id + "/revoke", merchant, null);
        assertThat(redis.hasKey(cacheKey)).as("revocation takes effect at once").isFalse();
        assertThat(verify(id, secret)).isEqualTo(401);
    }

    @Test
    void merchantsCannotTouchEachOthersKeys() {
        UUID owner = signup("owner@shop.test");
        UUID other = signup("other@shop.test");
        String id = call(HttpMethod.POST, "/dashboard/api-keys", owner, null).getBody().get("key_id").asText();
        assertThat(call(HttpMethod.POST, "/dashboard/api-keys/" + id + "/revoke", other, null)
                .getStatusCode().value()).isEqualTo(404);
    }

    @Test
    void bankAccountIsEncryptedAndShownMasked() {
        UUID merchant = signup("bank@shop.test");
        JsonNode profile = call(HttpMethod.PUT, "/dashboard/profile/bank-account", merchant,
                Map.of("account", "123456789012", "ifsc", "MOCK0000001")).getBody();
        assertThat(profile.toString()).contains("9012").doesNotContain("123456789012");
        byte[] stored = jdbc.sql("SELECT settlement_acct_enc FROM merchants WHERE id = ?").param(merchant)
                .query((rs, n) -> rs.getBytes(1)).single();
        assertThat(new String(stored, java.nio.charset.StandardCharsets.ISO_8859_1)).doesNotContain("123456789012");
        assertThat(call(HttpMethod.GET, "/internal/merchants/" + merchant + "/payout-account", null, null).getBody()
                .get("account").asText()).isEqualTo("123456789012");
    }

    @Test
    void signatureCanBeVerifiedWithTheSigningSecret() {
        UUID merchant = signup("sign@shop.test");
        String secret = call(HttpMethod.GET, "/dashboard/signing-secret", merchant, null).getBody()
                .get("signing_secret").asText();
        String signature = call(HttpMethod.POST, "/internal/merchants/" + merchant + "/sign", null,
                Map.of("payload", "order_1|pay_1")).getBody().get("signature").asText();
        assertThat(Hmac.verify(secret, "order_1|pay_1", signature)).isTrue();
    }

    @Test
    void webhookEndpointsRejectInternalUrlsAndUnknownEvents() {
        UUID merchant = signup("hooks@shop.test");
        assertThat(call(HttpMethod.POST, "/dashboard/webhooks", merchant,
                Map.of("url", "http://169.254.169.254/latest")).getStatusCode().value()).isEqualTo(400);
        assertThat(call(HttpMethod.POST, "/dashboard/webhooks", merchant,
                Map.of("url", "https://1.1.1.1/h", "events", new String[] {"nope"})).getStatusCode().value())
                .isEqualTo(400);
        var ok = call(HttpMethod.POST, "/dashboard/webhooks", merchant,
                Map.of("url", "https://1.1.1.1/h", "events", new String[] {"payment.captured"}));
        assertThat(ok.getStatusCode().value()).isEqualTo(201);
        assertThat(ok.getBody().get("secret").asText()).startsWith("whsec_");
    }

    @Test
    void requestsThatBypassTheGatewayAreRefused() {
        var response = http.getForEntity("/internal/merchants/" + UUID.randomUUID(), JsonNode.class);
        assertThat(response.getStatusCode().value()).isEqualTo(403);
        assertThat(response.getBody().at("/error/request_id").asText()).startsWith("req_");
    }

    private UUID signup(String email) {
        var response = call(HttpMethod.POST, "/dashboard/auth/signup", null, signupBody(email));
        assertThat(response.getStatusCode().value()).isEqualTo(201);
        return jdbc.sql("SELECT id FROM merchants WHERE email = ?").param(email).query(UUID.class).single();
    }

    private static Map<String, String> signupBody(String email) {
        return Map.of("email", email, "password", "correct-horse", "business_name", "Shop");
    }

    private int verify(String id, String secret) {
        return call(HttpMethod.POST, "/internal/keys/verify", null, Map.of("key_id", id, "key_secret", secret))
                .getStatusCode().value();
    }

    private ResponseEntity<JsonNode> call(HttpMethod method, String path, UUID merchant, Object body) {
        HttpHeaders headers = new HttpHeaders();
        headers.set(Headers.INTERNAL_TOKEN, "test-internal");
        if (merchant != null) {
            headers.set(Headers.MERCHANT_ID, merchant.toString());
        }
        return http.exchange(path, method, new HttpEntity<>(body, headers), JsonNode.class);
    }
}
