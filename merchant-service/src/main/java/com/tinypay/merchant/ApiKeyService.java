package com.tinypay.merchant;

import com.tinypay.common.Hmac;
import com.tinypay.common.Ids;
import com.tinypay.common.web.ApiException;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * API keys. The secret is shown once and stored only as a BCrypt hash. BCrypt is slow by design, so
 * a successful check is cached in Redis for five minutes; the gateway reads that cache directly.
 */
@Service
public class ApiKeyService {

    private static final Logger log = LoggerFactory.getLogger(ApiKeyService.class);
    private static final Duration CACHE_TTL = Duration.ofMinutes(5);
    private static final int ROTATION_GRACE_HOURS = 24;

    private final JdbcClient jdbc;
    private final PasswordEncoder passwords;
    private final StringRedisTemplate redis;

    public ApiKeyService(JdbcClient jdbc, PasswordEncoder passwords, StringRedisTemplate redis) {
        this.jdbc = jdbc;
        this.passwords = passwords;
        this.redis = redis;
    }

    public record Created(String keyId, String keySecret) {}

    public record View(String keyId, String mode, String status, OffsetDateTime expiresAt, OffsetDateTime createdAt,
                       OffsetDateTime lastUsedAt) {}

    private record Stored(UUID merchantId, String secretHash, String status, OffsetDateTime expiresAt) {

        boolean usable() {
            return !"REVOKED".equals(status) && (expiresAt == null || expiresAt.toInstant().isAfter(Instant.now()));
        }
    }

    public Created create(UUID merchantId) {
        String keyId = "tp_test_" + Ids.base62(14);
        String secret = Base64.getUrlEncoder().withoutPadding().encodeToString(Ids.bytes(32));
        jdbc.sql("INSERT INTO api_keys (key_id, merchant_id, secret_hash) VALUES (?, ?, ?)")
                .params(keyId, merchantId, passwords.encode(secret)).update();
        return new Created(keyId, secret);
    }

    public List<View> list(UUID merchantId) {
        return jdbc.sql("SELECT key_id, mode, status, expires_at, created_at, last_used_at FROM api_keys "
                + "WHERE merchant_id = ? ORDER BY created_at DESC").param(merchantId).query(View.class).list();
    }

    /** Issues a new key and leaves the old one working for 24 hours, so merchants can switch without downtime. */
    @Transactional
    public Created rotate(UUID merchantId, String keyId) {
        int updated = jdbc.sql("UPDATE api_keys SET status = 'EXPIRING', expires_at = now() + make_interval(hours => ?) "
                + "WHERE key_id = ? AND merchant_id = ? AND status = 'ACTIVE'")
                .params(ROTATION_GRACE_HOURS, keyId, merchantId).update();
        if (updated == 0) {
            throw ApiException.conflict("key_not_active", "Only an active key can be rotated");
        }
        return create(merchantId);
    }

    @Transactional
    public void revoke(UUID merchantId, String keyId) {
        int updated = jdbc.sql("UPDATE api_keys SET status = 'REVOKED' WHERE key_id = ? AND merchant_id = ?")
                .params(keyId, merchantId).update();
        if (updated == 0) {
            throw ApiException.notFound("api_key");
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                evict(keyId);
            }
        });
    }

    /** Checks a key for the gateway and caches the result. */
    public UUID verify(String keyId, String secret) {
        Stored key = find(keyId);
        if (key == null || !key.usable() || !passwords.matches(secret, key.secretHash())) {
            throw ApiException.unauthorized("invalid_api_key", "The API key is invalid, expired or revoked");
        }
        Duration ttl = CACHE_TTL;
        if (key.expiresAt() != null) {
            Duration left = Duration.between(Instant.now(), key.expiresAt());
            ttl = left.compareTo(ttl) < 0 ? left : ttl;
        }
        String hash = Hmac.hash(secret);
        try {
            redis.opsForValue().set("auth:index:" + keyId, hash, CACHE_TTL.plusMinutes(1));
            redis.opsForValue().set(cacheKey(keyId, hash), key.merchantId().toString(), ttl);
            if (!find(keyId).usable()) {
                evict(keyId); // revoked while we were checking
            }
        } catch (DataAccessException e) {
            log.warn("Redis unavailable, API key check not cached");
        }
        jdbc.sql("UPDATE api_keys SET last_used_at = now() WHERE key_id = ?").param(keyId).update();
        return key.merchantId();
    }

    /** Maps a public key ID to its merchant, for the checkout page. */
    public UUID merchantOf(String keyId) {
        Stored key = find(keyId);
        if (key == null || !key.usable()) {
            throw ApiException.notFound("api_key");
        }
        return key.merchantId();
    }

    private void evict(String keyId) {
        String hash = redis.opsForValue().get("auth:index:" + keyId);
        if (hash != null) {
            redis.delete(List.of(cacheKey(keyId, hash), "auth:index:" + keyId));
        }
    }

    private Stored find(String keyId) {
        return jdbc.sql("SELECT merchant_id, secret_hash, status, expires_at FROM api_keys WHERE key_id = ?")
                .param(keyId).query(Stored.class).optional().orElse(null);
    }

    private static String cacheKey(String keyId, String secretHash) {
        return "auth:key:" + keyId + ":" + secretHash;
    }
}
