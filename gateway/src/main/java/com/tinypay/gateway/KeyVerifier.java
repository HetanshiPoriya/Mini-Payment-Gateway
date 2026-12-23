package com.tinypay.gateway;

import com.tinypay.common.CommonProperties;
import com.tinypay.common.Headers;
import com.tinypay.common.Hmac;
import com.tinypay.gateway.GatewayApplication.GatewayProperties;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.reactive.function.client.WebClientResponseException;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/**
 * Finds the merchant behind an API key. The merchant service does the slow hash check and stores the
 * answer in Redis for five minutes; revoking a key removes it at once.
 */
@Component
public class KeyVerifier {

    private final ReactiveStringRedisTemplate redis;
    private final WebClient merchants;
    private final Map<String, Mono<String>> running = new ConcurrentHashMap<>();

    public KeyVerifier(ReactiveStringRedisTemplate redis, WebClient.Builder builder, GatewayProperties properties,
            CommonProperties common) {
        this.redis = redis;
        this.merchants = builder.baseUrl(properties.merchantServiceUrl())
                .defaultHeader(Headers.INTERNAL_TOKEN, common.internalToken()).build();
    }

    /** Empty when the key is not valid. */
    public Mono<String> merchantOf(String keyId, String secret) {
        String id = keyId + ":" + Hmac.hash(secret);
        return redis.opsForValue().get("auth:key:" + id)
                // Replies arrive on the one thread that reads from Redis. Handling the rest of the request
                // there would make every other Redis reply wait for it.
                .publishOn(Schedulers.parallel())
                .onErrorResume(e -> Mono.empty())
                .switchIfEmpty(Mono.defer(() -> running.computeIfAbsent(id, k -> ask(keyId, secret)
                        .doFinally(end -> running.remove(k)).cache())));
    }

    /**
     * The hash check is slow on purpose. Requests that arrive together with the same key share one check,
     * otherwise a busy merchant whose cache entry has just expired would swamp the merchant service.
     */
    private Mono<String> ask(String keyId, String secret) {
        return merchants.post().uri("/internal/keys/verify")
                .bodyValue(Map.of("key_id", keyId, "key_secret", secret)).retrieve()
                .bodyToMono(new ParameterizedTypeReference<Map<String, String>>() {})
                .timeout(Duration.ofSeconds(5))
                .map(body -> body.get("merchant_id"))
                .onErrorResume(WebClientResponseException.Unauthorized.class, e -> Mono.empty());
    }
}
