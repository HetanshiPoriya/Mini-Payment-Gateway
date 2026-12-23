package com.tinypay.merchant;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** For the other TinyPay services only; the gateway has no route to /internal. */
@RestController
@RequestMapping("/internal")
public class InternalController {

    private final MerchantService merchants;
    private final ApiKeyService keys;
    private final WebhookEndpointService webhooks;

    public InternalController(MerchantService merchants, ApiKeyService keys, WebhookEndpointService webhooks) {
        this.merchants = merchants;
        this.keys = keys;
        this.webhooks = webhooks;
    }

    public record KeyCheck(String keyId, String keySecret) {}

    public record SignRequest(String payload) {}

    @PostMapping("/keys/verify")
    Map<String, UUID> verify(@RequestBody KeyCheck check) {
        return Map.of("merchant_id", keys.verify(check.keyId(), check.keySecret()));
    }

    @GetMapping("/keys/{keyId}")
    Map<String, UUID> keyOwner(@PathVariable String keyId) {
        return Map.of("merchant_id", keys.merchantOf(keyId));
    }

    @GetMapping("/merchants/{id}")
    MerchantService.Profile merchant(@PathVariable UUID id) {
        return merchants.profile(id);
    }

    @PostMapping("/merchants/{id}/sign")
    Map<String, String> sign(@PathVariable UUID id, @RequestBody SignRequest request) {
        return Map.of("signature", merchants.sign(id, request.payload()));
    }

    @GetMapping("/merchants/{id}/payout-account")
    MerchantService.PayoutAccount payoutAccount(@PathVariable UUID id) {
        return merchants.payoutAccount(id);
    }

    @GetMapping("/merchants/{id}/webhook-endpoints")
    List<WebhookEndpointService.Endpoint> endpoints(@PathVariable UUID id) {
        return webhooks.active(id);
    }
}
