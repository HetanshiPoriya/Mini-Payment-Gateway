package com.tinypay.webhooks;

import com.tinypay.common.Hmac;
import com.tinypay.common.security.UrlGuard;
import com.tinypay.webhooks.EndpointClient.Endpoint;
import com.tinypay.webhooks.WebhookApplication.WebhookProperties;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadLocalRandom;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Sends due webhooks. Claiming uses SKIP LOCKED, so several instances can share the queue. A claim is
 * a 30-second lease: if we crash mid-delivery the row simply becomes due again. That can deliver an
 * event twice, which is why merchants dedupe on the event ID.
 */
@Component
public class DeliveryWorker {

    private static final Logger log = LoggerFactory.getLogger(DeliveryWorker.class);
    private static final int BATCH = 50;

    private final JdbcClient jdbc;
    private final EndpointClient endpoints;
    private final UrlGuard urls;
    private final WebhookProperties properties;
    private final MeterRegistry metrics;
    private final Map<UUID, Integer> inFlight = new ConcurrentHashMap<>();
    private final ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor();
    private final HttpClient http;

    public DeliveryWorker(JdbcClient jdbc, EndpointClient endpoints, UrlGuard urls, WebhookProperties properties,
            MeterRegistry metrics) {
        this.jdbc = jdbc;
        this.endpoints = endpoints;
        this.urls = urls;
        this.properties = properties;
        this.metrics = metrics;
        this.http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(properties.timeout())
                .followRedirects(HttpClient.Redirect.NEVER) // a redirect could lead back into our network
                .build();
        metrics.gauge("webhook_backlog", jdbc, db -> number(db, "count(*)"));
        metrics.gauge("webhook_oldest_undelivered_seconds", jdbc,
                db -> number(db, "COALESCE(EXTRACT(EPOCH FROM now() - min(created_at)), 0)"));
    }

    record Delivery(long id, String eventId, UUID endpointId, UUID merchantId, int attempts) {}

    @Scheduled(fixedDelay = 500)
    public void deliverDue() {
        while (inFlight.values().stream().mapToInt(Integer::intValue).sum() < properties.maxInFlight()) {
            // A slow merchant only ever holds up its own queue.
            UUID[] busy = inFlight.entrySet().stream().filter(e -> e.getValue() >= properties.perMerchant())
                    .map(Map.Entry::getKey).toArray(UUID[]::new);
            List<Delivery> due = jdbc.sql("""
                    UPDATE webhook_deliveries SET next_attempt_at = now() + interval '30 seconds'
                    WHERE id IN (SELECT id FROM webhook_deliveries
                                 WHERE status IN ('PENDING', 'RETRYING') AND next_attempt_at <= now()
                                   AND merchant_id <> ALL (?)
                                 ORDER BY next_attempt_at LIMIT ? FOR UPDATE SKIP LOCKED)
                    RETURNING id, event_id, endpoint_id, merchant_id, attempts""")
                    .params(busy, BATCH).query(Delivery.class).list();
            for (Delivery d : due) {
                inFlight.merge(d.merchantId(), 1, Integer::sum);
                pool.submit(() -> {
                    try {
                        deliver(d);
                    } catch (RuntimeException e) {
                        log.warn("Delivery {} will be retried when its lease ends", d.id(), e);
                    } finally {
                        inFlight.computeIfPresent(d.merchantId(), (m, n) -> n > 1 ? n - 1 : null);
                    }
                });
            }
            if (due.size() < BATCH) {
                return;
            }
        }
    }

    private void deliver(Delivery d) {
        Endpoint endpoint = endpoints.of(d.merchantId()).stream().filter(e -> e.id().equals(d.endpointId()))
                .findFirst().orElse(null);
        if (endpoint == null) {
            finish(d, "FAILED", null, "The endpoint was removed");
            return;
        }
        String problem = urls.problemWith(endpoint.url());
        if (problem != null) {
            retryLater(d, null, "URL " + problem);
            return;
        }
        String payload = jdbc.sql("SELECT payload FROM webhook_events WHERE id = ?").param(d.eventId())
                .query(String.class).single();
        String timestamp = Long.toString(Instant.now().getEpochSecond());
        HttpRequest request = HttpRequest.newBuilder(URI.create(endpoint.url())).timeout(properties.timeout())
                .header("Content-Type", "application/json")
                .header("User-Agent", "TinyPay-Webhooks/1.0")
                .header("X-TinyPay-Event-Id", d.eventId())
                .header("X-TinyPay-Timestamp", timestamp)
                .header("X-TinyPay-Signature", Hmac.sha256Hex(endpoint.secret(), timestamp + "." + payload))
                .POST(HttpRequest.BodyPublishers.ofString(payload)).build();
        try {
            HttpResponse<java.io.InputStream> response = http.send(request, HttpResponse.BodyHandlers.ofInputStream());
            response.body().close(); // the reply body is never read, so it cannot be used to tie us up
            int status = response.statusCode();
            if (status >= 200 && status < 300) {
                finish(d, "DELIVERED", status, null);
            } else {
                retryLater(d, status, "HTTP " + status);
            }
        } catch (IOException e) {
            retryLater(d, null, e.getClass().getSimpleName()
                    + (e.getMessage() == null ? "" : ": " + e.getMessage()));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void retryLater(Delivery d, Integer statusCode, String error) {
        int attempts = d.attempts() + 1;
        if (attempts > properties.backoff().size()) {
            finish(d, "FAILED", statusCode, error);
            return;
        }
        jdbc.sql("""
                UPDATE webhook_deliveries SET status = 'RETRYING', attempts = ?, last_status_code = ?, last_error = ?,
                       next_attempt_at = now() + make_interval(secs => ?) WHERE id = ?""")
                .params(attempts, statusCode, shorten(error),
                        nextDelay(properties.backoff(), attempts).toMillis() / 1000.0, d.id()).update();
        metrics.counter("webhook_deliveries_total", "status", "RETRYING").increment();
    }

    private void finish(Delivery d, String status, Integer statusCode, String error) {
        jdbc.sql("""
                UPDATE webhook_deliveries SET status = ?, attempts = ?, last_status_code = ?, last_error = ?,
                       delivered_at = CASE WHEN ? = 'DELIVERED' THEN now() END WHERE id = ?""")
                .params(status, d.attempts() + 1, statusCode, shorten(error), status, d.id()).update();
        metrics.counter("webhook_deliveries_total", "status", status).increment();
    }

    /** The configured wait plus up to 10% at random, so merchants coming back up are not hit all at once. */
    static Duration nextDelay(List<Duration> backoff, int failedAttempts) {
        long base = backoff.get(Math.min(failedAttempts, backoff.size()) - 1).toMillis();
        return Duration.ofMillis(base + ThreadLocalRandom.current().nextLong(base / 10 + 1));
    }

    private static String shorten(String s) {
        return s == null || s.length() <= 500 ? s : s.substring(0, 500);
    }

    private static double number(JdbcClient db, String expression) {
        return db.sql("SELECT " + expression + " FROM webhook_deliveries WHERE status IN ('PENDING', 'RETRYING')")
                .query(Double.class).single();
    }

    @PreDestroy
    void stop() {
        pool.shutdown();
    }
}
