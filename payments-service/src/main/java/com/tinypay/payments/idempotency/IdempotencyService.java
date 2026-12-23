package com.tinypay.payments.idempotency;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tinypay.common.Hmac;
import com.tinypay.common.web.ApiException;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.UUID;
import java.util.function.Supplier;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.slf4j.MDC;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Makes POST requests safe to retry. The primary key (merchant, key) lets exactly one request claim a
 * key; every later request with that key gets the first one's stored answer.
 */
@Service
public class IdempotencyService {

    private final JdbcClient jdbc;
    private final ObjectMapper json;
    private final TransactionTemplate tx;
    private final MeterRegistry metrics;

    public IdempotencyService(JdbcClient jdbc, ObjectMapper json, PlatformTransactionManager transactions,
            MeterRegistry metrics) {
        this.jdbc = jdbc;
        this.json = json;
        this.tx = new TransactionTemplate(transactions);
        this.metrics = metrics;
    }

    private record Stored(String requestHash, String status, Integer responseCode, String responseBody) {}

    /**
     * For work that only touches our database. The result and the stored response commit together, so a
     * crash leaves either both or neither.
     */
    public ResponseEntity<String> inTransaction(UUID merchantId, String key, String operation, Object request,
            int status, Supplier<Object> action) {
        return run(merchantId, key, operation, request, () -> tx.execute(t -> {
            String body = write(action.get());
            complete(merchantId, key, status, body);
            return response(status, body);
        }));
    }

    /**
     * For work that calls the bank. The action itself must be safe to run again, because a crash before
     * the response is stored lets a later retry run it a second time.
     */
    public ResponseEntity<String> execute(UUID merchantId, String key, String operation, Object request,
            Supplier<ResponseEntity<?>> action) {
        return run(merchantId, key, operation, request, () -> {
            ResponseEntity<?> result = action.get();
            String body = write(result.getBody());
            complete(merchantId, key, result.getStatusCode().value(), body);
            return response(result.getStatusCode().value(), body);
        });
    }

    private ResponseEntity<String> run(UUID merchantId, String key, String operation, Object request,
            Supplier<ResponseEntity<String>> work) {
        if (key == null || key.isBlank() || key.length() > 255) {
            throw ApiException.badRequest("idempotency_key_required",
                    "Send an Idempotency-Key header of 1 to 255 characters", null);
        }
        String hash = Hmac.hash(operation + "\n" + write(request));
        if (!claim(merchantId, key, hash)) {
            return replay(merchantId, key, hash);
        }
        try {
            return work.get();
        } catch (ApiException e) {
            // Business errors are stored too, so a retry gets the same answer.
            complete(merchantId, key, e.status(), write(e.toBody(MDC.get("request_id"))));
            throw e;
        } catch (RuntimeException e) {
            jdbc.sql("DELETE FROM idempotency_keys WHERE merchant_id = ? AND idem_key = ? AND status = 'IN_PROGRESS'")
                    .params(merchantId, key).update();
            throw e;
        }
    }

    /** A claim still in progress after two minutes belongs to a crashed request and may be taken over. */
    private boolean claim(UUID merchantId, String key, String hash) {
        return jdbc.sql("""
                INSERT INTO idempotency_keys AS k (merchant_id, idem_key, request_hash, status)
                VALUES (?, ?, ?, 'IN_PROGRESS')
                ON CONFLICT (merchant_id, idem_key) DO UPDATE SET created_at = now()
                  WHERE k.status = 'IN_PROGRESS' AND k.request_hash = excluded.request_hash
                    AND k.created_at < now() - interval '2 minutes'""")
                .params(merchantId, key, hash).update() == 1;
    }

    private ResponseEntity<String> replay(UUID merchantId, String key, String hash) {
        Stored stored = jdbc.sql("SELECT request_hash, status, response_code, response_body::text AS response_body "
                + "FROM idempotency_keys WHERE merchant_id = ? AND idem_key = ?")
                .params(merchantId, key).query(Stored.class).optional().orElse(null);
        if (stored != null && !stored.requestHash().equals(hash)) {
            throw new ApiException(422, "IDEMPOTENCY_ERROR", "key_reused",
                    "This Idempotency-Key was already used with different parameters", null);
        }
        if (stored == null || "IN_PROGRESS".equals(stored.status())) {
            throw new ApiException(409, "IDEMPOTENCY_ERROR", "request_in_progress",
                    "A request with this Idempotency-Key is still running. Retry shortly.", null);
        }
        metrics.counter("idempotent_replays_total").increment();
        return ResponseEntity.status(stored.responseCode()).contentType(MediaType.APPLICATION_JSON)
                .header("Idempotent-Replay", "true").body(stored.responseBody());
    }

    private void complete(UUID merchantId, String key, int status, String body) {
        jdbc.sql("UPDATE idempotency_keys SET status = 'COMPLETED', response_code = ?, response_body = ?::json "
                + "WHERE merchant_id = ? AND idem_key = ?").params(status, body, merchantId, key).update();
    }

    private static ResponseEntity<String> response(int status, String body) {
        return ResponseEntity.status(status).contentType(MediaType.APPLICATION_JSON).body(body);
    }

    private String write(Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    @Scheduled(cron = "0 5 * * * *")
    @SchedulerLock(name = "idempotencyCleanup")
    public void cleanUp() {
        jdbc.sql("DELETE FROM idempotency_keys WHERE created_at < now() - interval '24 hours'").update();
    }
}
