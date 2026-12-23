package com.tinypay.gateway;

import java.time.Duration;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/** Fixed one-minute windows in Redis. If Redis is down, requests are let through. */
@Component
public class RateLimiter {

    private static final Logger log = LoggerFactory.getLogger(RateLimiter.class);

    private final ReactiveStringRedisTemplate redis;

    public RateLimiter(ReactiveStringRedisTemplate redis) {
        this.redis = redis;
    }

    public Mono<Boolean> allow(String who, int perMinute) {
        String key = "rate:" + who + ":" + System.currentTimeMillis() / 60_000;
        return redis.opsForValue().increment(key)
                .flatMap(n -> n == 1 ? redis.expire(key, Duration.ofMinutes(2)).thenReturn(n) : Mono.just(n))
                .map(n -> n <= perMinute)
                .publishOn(Schedulers.parallel()) // see KeyVerifier
                .onErrorResume(e -> {
                    log.warn("Redis unavailable, not rate limiting");
                    return Mono.just(true);
                });
    }
}
