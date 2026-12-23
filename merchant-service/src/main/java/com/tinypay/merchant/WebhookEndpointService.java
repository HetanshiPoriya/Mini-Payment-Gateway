package com.tinypay.merchant;

import com.tinypay.common.AesGcm;
import com.tinypay.common.Ids;
import com.tinypay.common.events.Topics;
import com.tinypay.common.security.UrlGuard;
import com.tinypay.common.web.ApiException;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

/** Where each merchant wants events delivered, and the per-endpoint secret that signs them. */
@Service
public class WebhookEndpointService {

    private final JdbcClient jdbc;
    private final AesGcm encryption;
    private final UrlGuard urls;

    public WebhookEndpointService(JdbcClient jdbc, AesGcm encryption, UrlGuard urls) {
        this.jdbc = jdbc;
        this.encryption = encryption;
        this.urls = urls;
    }

    public record Endpoint(UUID id, String url, List<String> events, String secret) {}

    public Endpoint create(UUID merchantId, String url, List<String> events) {
        String problem = urls.problemWith(url);
        if (problem != null) {
            throw ApiException.badRequest("unsafe_url", "url " + problem, "url");
        }
        List<String> wanted = events == null || events.isEmpty() ? Topics.WEBHOOK_EVENTS : events;
        for (String event : wanted) {
            if (!Topics.WEBHOOK_EVENTS.contains(event)) {
                throw ApiException.badRequest("unknown_event", "Unknown event " + event, "events");
            }
        }
        Endpoint endpoint = new Endpoint(UUID.randomUUID(), url, wanted, "whsec_" + Ids.base62(40));
        jdbc.sql("INSERT INTO webhook_endpoints (id, merchant_id, url, events, secret_enc) VALUES (?, ?, ?, ?, ?)")
                .params(endpoint.id(), merchantId, url, wanted.toArray(String[]::new),
                        encryption.seal(endpoint.secret()))
                .update();
        return endpoint;
    }

    public List<Endpoint> active(UUID merchantId) {
        return jdbc.sql("SELECT id, url, events, secret_enc FROM webhook_endpoints "
                + "WHERE merchant_id = ? AND active ORDER BY created_at")
                .param(merchantId)
                .query((rs, n) -> new Endpoint(rs.getObject(1, UUID.class), rs.getString(2),
                        List.of((String[]) rs.getArray(3).getArray()), encryption.open(rs.getBytes(4))))
                .list();
    }

    public void remove(UUID merchantId, UUID id) {
        int updated = jdbc.sql("UPDATE webhook_endpoints SET active = false WHERE id = ? AND merchant_id = ?")
                .params(id, merchantId).update();
        if (updated == 0) {
            throw ApiException.notFound("webhook_endpoint");
        }
    }
}
