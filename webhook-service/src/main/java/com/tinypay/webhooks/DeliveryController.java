package com.tinypay.webhooks;

import com.tinypay.common.Headers;
import com.tinypay.common.web.ApiException;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/dashboard/webhooks/deliveries")
public class DeliveryController {

    private final JdbcClient jdbc;

    public DeliveryController(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public record View(long id, String eventId, String type, UUID endpointId, String status, int attempts,
                       Integer lastStatusCode, String lastError, OffsetDateTime nextAttemptAt,
                       OffsetDateTime deliveredAt, OffsetDateTime createdAt) {}

    @GetMapping
    List<View> latest(@RequestHeader(Headers.MERCHANT_ID) UUID merchant) {
        return jdbc.sql("""
                SELECT d.id, d.event_id, e.type, d.endpoint_id, d.status, d.attempts, d.last_status_code, d.last_error,
                       d.next_attempt_at, d.delivered_at, d.created_at
                FROM webhook_deliveries d JOIN webhook_events e ON e.id = d.event_id
                WHERE d.merchant_id = ? ORDER BY d.id DESC LIMIT 100""").param(merchant).query(View.class).list();
    }

    /** Queues the event again, with a fresh set of retries. */
    @PostMapping("/{id}/redeliver")
    @ResponseStatus(HttpStatus.ACCEPTED)
    void redeliver(@RequestHeader(Headers.MERCHANT_ID) UUID merchant, @PathVariable long id) {
        int updated = jdbc.sql("UPDATE webhook_deliveries SET status = 'PENDING', attempts = 0, next_attempt_at = now() "
                + "WHERE id = ? AND merchant_id = ?").params(id, merchant).update();
        if (updated == 0) {
            throw ApiException.notFound("delivery");
        }
    }
}
