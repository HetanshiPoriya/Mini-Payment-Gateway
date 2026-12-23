package com.tinypay.merchant;

import com.tinypay.common.Headers;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/dashboard")
public class DashboardController {

    private final MerchantService merchants;
    private final ApiKeyService keys;
    private final WebhookEndpointService webhooks;

    public DashboardController(MerchantService merchants, ApiKeyService keys, WebhookEndpointService webhooks) {
        this.merchants = merchants;
        this.keys = keys;
        this.webhooks = webhooks;
    }

    public record BankAccount(@NotBlank @Pattern(regexp = "\\d{9,18}", message = "must be 9 to 18 digits") String account,
                              @NotBlank @Pattern(regexp = "[A-Z]{4}0[A-Z0-9]{6}", message = "is not a valid IFSC")
                              String ifsc) {}

    public record NewEndpoint(@NotBlank @Size(max = 500) String url, List<String> events) {}

    @GetMapping("/profile")
    MerchantService.Profile profile(@RequestHeader(Headers.MERCHANT_ID) UUID merchant) {
        return merchants.profile(merchant);
    }

    @PutMapping("/profile/bank-account")
    MerchantService.Profile bankAccount(@RequestHeader(Headers.MERCHANT_ID) UUID merchant,
            @Valid @RequestBody BankAccount body) {
        return merchants.updateBankAccount(merchant, body.account(), body.ifsc());
    }

    @GetMapping("/signing-secret")
    Map<String, String> signingSecret(@RequestHeader(Headers.MERCHANT_ID) UUID merchant) {
        return Map.of("signing_secret", merchants.signingSecret(merchant));
    }

    @GetMapping("/api-keys")
    List<ApiKeyService.View> keys(@RequestHeader(Headers.MERCHANT_ID) UUID merchant) {
        return keys.list(merchant);
    }

    @PostMapping("/api-keys")
    @ResponseStatus(HttpStatus.CREATED)
    ApiKeyService.Created createKey(@RequestHeader(Headers.MERCHANT_ID) UUID merchant) {
        return keys.create(merchant);
    }

    @PostMapping("/api-keys/{id}/rotate")
    @ResponseStatus(HttpStatus.CREATED)
    ApiKeyService.Created rotateKey(@RequestHeader(Headers.MERCHANT_ID) UUID merchant, @PathVariable String id) {
        return keys.rotate(merchant, id);
    }

    @PostMapping("/api-keys/{id}/revoke")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void revokeKey(@RequestHeader(Headers.MERCHANT_ID) UUID merchant, @PathVariable String id) {
        keys.revoke(merchant, id);
    }

    @GetMapping("/webhooks")
    List<WebhookEndpointService.Endpoint> endpoints(@RequestHeader(Headers.MERCHANT_ID) UUID merchant) {
        return webhooks.active(merchant);
    }

    @PostMapping("/webhooks")
    @ResponseStatus(HttpStatus.CREATED)
    WebhookEndpointService.Endpoint createEndpoint(@RequestHeader(Headers.MERCHANT_ID) UUID merchant,
            @Valid @RequestBody NewEndpoint body) {
        return webhooks.create(merchant, body.url(), body.events());
    }

    @DeleteMapping("/webhooks/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void removeEndpoint(@RequestHeader(Headers.MERCHANT_ID) UUID merchant, @PathVariable UUID id) {
        webhooks.remove(merchant, id);
    }
}
