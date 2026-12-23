package com.booknook;

import com.booknook.BookNookApplication.ShopProperties;
import com.fasterxml.jackson.databind.JsonNode;
import java.time.Duration;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClient;

/**
 * The shop's side of the integration. A real merchant copies its key from the dashboard into its
 * settings; to make the demo start with one command, this signs up and fetches a key by itself.
 */
@Component
public class TinyPayClient {

    private static final Logger log = LoggerFactory.getLogger(TinyPayClient.class);

    public record Credentials(String keyId, String keySecret, String signingSecret, String webhookSecret) {}

    private final ShopProperties properties;
    private final RestClient http;
    private volatile Credentials credentials;

    public TinyPayClient(ShopProperties properties, RestClient.Builder builder) {
        this.properties = properties;
        this.http = builder.baseUrl(properties.apiUrl()).build();
    }

    /** Null until the shop is connected. */
    public Credentials credentials() {
        return credentials;
    }

    /** @param idempotencyKey our own order number, so retrying this call can never create two orders */
    public String createOrder(String idempotencyKey, long amountPaise, String book) {
        Credentials c = credentials;
        return http.post().uri("/v1/orders").headers(h -> h.setBasicAuth(c.keyId(), c.keySecret()))
                .header("Idempotency-Key", idempotencyKey)
                .body(Map.of("amount", amountPaise, "currency", "INR", "receipt", idempotencyKey,
                        "notes", Map.of("book", book), "callback_url", properties.publicUrl() + "/callback"))
                .retrieve().body(JsonNode.class).get("id").asText();
    }

    @EventListener(ApplicationReadyEvent.class)
    public void connectInBackground() {
        Thread.ofVirtual().start(() -> {
            while (credentials == null) {
                try {
                    credentials = connect();
                    log.info("Connected to TinyPay with key {}", credentials.keyId());
                } catch (RuntimeException e) {
                    log.info("TinyPay is not ready yet: {}", e.getMessage());
                    try {
                        Thread.sleep(Duration.ofSeconds(4));
                    } catch (InterruptedException interrupted) {
                        return;
                    }
                }
            }
        });
    }

    private Credentials connect() {
        String token = login();
        call("PUT", "/dashboard/profile/bank-account", token, Map.of("account", "000111222333", "ifsc", "MOCK0000001"));
        for (JsonNode old : call("GET", "/dashboard/api-keys", token, null)) {
            if (!"REVOKED".equals(old.get("status").asText())) {
                call("POST", "/dashboard/api-keys/" + old.get("key_id").asText() + "/revoke", token, null);
            }
        }
        for (JsonNode old : call("GET", "/dashboard/webhooks", token, null)) {
            call("DELETE", "/dashboard/webhooks/" + old.get("id").asText(), token, null);
        }
        JsonNode key = call("POST", "/dashboard/api-keys", token, null);
        JsonNode hook = call("POST", "/dashboard/webhooks", token, Map.of("url", properties.webhookUrl()));
        JsonNode signing = call("GET", "/dashboard/signing-secret", token, null);
        return new Credentials(key.get("key_id").asText(), key.get("key_secret").asText(),
                signing.get("signing_secret").asText(), hook.get("secret").asText());
    }

    private String login() {
        try {
            return call("POST", "/dashboard/auth/login", null,
                    Map.of("email", properties.email(), "password", properties.password())).get("access_token").asText();
        } catch (HttpClientErrorException.Unauthorized e) {
            return call("POST", "/dashboard/auth/signup", null, Map.of("email", properties.email(),
                    "password", properties.password(), "business_name", "BookNook", "category", "Books",
                    "website", properties.publicUrl())).get("access_token").asText();
        }
    }

    private JsonNode call(String method, String path, String token, Object body) {
        var request = http.method(org.springframework.http.HttpMethod.valueOf(method)).uri(path);
        if (token != null) {
            request.headers(h -> h.setBearerAuth(token));
        }
        if (body != null) {
            request.body(body);
        }
        return request.retrieve().body(JsonNode.class);
    }
}
