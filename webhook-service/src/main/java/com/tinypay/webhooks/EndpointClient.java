package com.tinypay.webhooks;

import com.tinypay.common.web.InternalClients;
import com.tinypay.webhooks.WebhookApplication.WebhookProperties;
import java.util.List;
import java.util.UUID;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

/** Asks the merchant service where a merchant's events should go. */
@Component
public class EndpointClient {

    private final RestClient http;

    public EndpointClient(InternalClients clients, WebhookProperties properties) {
        this.http = clients.create(properties.merchantServiceUrl());
    }

    public record Endpoint(UUID id, String url, List<String> events, String secret) {}

    public List<Endpoint> of(UUID merchantId) {
        return http.get().uri("/internal/merchants/{id}/webhook-endpoints", merchantId).retrieve()
                .body(new ParameterizedTypeReference<>() {});
    }
}
