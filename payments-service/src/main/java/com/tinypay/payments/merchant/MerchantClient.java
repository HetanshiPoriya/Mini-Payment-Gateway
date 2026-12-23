package com.tinypay.payments.merchant;

import com.tinypay.common.web.ApiException;
import com.tinypay.common.web.InternalClients;
import com.tinypay.payments.PaymentsProperties;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClient;

/** Reads merchant settings from the merchant service, cached for a minute. */
@Component
public class MerchantClient {

    private static final long CACHE_NANOS = 60_000_000_000L;

    private final RestClient http;
    private final Map<UUID, Cached> cache = new ConcurrentHashMap<>();

    public MerchantClient(InternalClients clients, PaymentsProperties properties) {
        this.http = clients.create(properties.merchantServiceUrl());
    }

    public record Merchant(UUID id, String businessName, String kycStatus, long maxTxnPaise,
                           int cardFeeBps, int upiFeeBps, int fixedFeePaise, int gstBps) {}

    private record Cached(Merchant merchant, long at) {}

    private record Owner(UUID merchantId) {}

    private record Signature(String signature) {}

    public Merchant get(UUID id) {
        Cached cached = cache.get(id);
        if (cached == null || System.nanoTime() - cached.at() > CACHE_NANOS) {
            cached = new Cached(http.get().uri("/internal/merchants/{id}", id).retrieve().body(Merchant.class),
                    System.nanoTime());
            cache.put(id, cached);
        }
        return cached.merchant();
    }

    public UUID ownerOfKey(String keyId) {
        try {
            return http.get().uri("/internal/keys/{id}", keyId).retrieve().body(Owner.class).merchantId();
        } catch (HttpClientErrorException.NotFound e) {
            throw ApiException.notFound("api_key");
        }
    }

    public String sign(UUID merchantId, String payload) {
        return http.post().uri("/internal/merchants/{id}/sign", merchantId).body(Map.of("payload", payload))
                .retrieve().body(Signature.class).signature();
    }
}
