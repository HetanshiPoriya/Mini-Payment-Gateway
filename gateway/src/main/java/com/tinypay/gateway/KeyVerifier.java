package com.tinypay.gateway;

import com.tinypay.common.CommonProperties;
import com.tinypay.common.Headers;
import com.tinypay.common.Hmac;
import com.tinypay.gateway.GatewayApplication.GatewayProperties;
import java.time.Duration;
import java.util.Map;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.reactive.function.client.WebClientResponseException;
import reactor.core.publisher.Mono;

/**
 * Finds the merchant behind an API key. The merchant service does the slow hash check and stores the
 * answer in Redis for five minutes; revoking a key removes it at once.
 */
@Component
public class KeyVerifier {

    private final ReactiveStringRedisTemplate redis;
    private final WebClient merchants;

    public KeyVerifier(ReactiveStringRedisTemplate redis, WebClient.Builder builder, GatewayProperties properties,
            CommonProperties common) {
        this.redis = redis;
        this.merchants = builder.baseUrl(properties.merchantServiceUrl())
                .defaultHeader(Headers.INTERNAL_TOKEN, common.internalToken()).build();
    }

    /** Empty when the key is not valid. */
    public Mono<String> merchantOf(String keyId, String secret) {
        return redis.opsForValue().get("auth:key:" + keyId + ":" + Hmac.hash(secret))
                .onErrorResume(e -> Mono.empty())
                .switchIfEmpty(Mono.defer(() -> merchants.post().uri("/internal/keys/verify")
                        .bodyValue(Map.of("key_id", keyId, "key_secret", secret)).retrieve()
                        .bodyToMono(new ParameterizedTypeReference<Map<String, String>>() {})
                        .timeout(Duration.ofSeconds(5))
                        .map(body -> body.get("merchant_id"))
                        .onErrorResume(WebClientResponseException.Unauthorized.class, e -> Mono.empty())));
    }
}
