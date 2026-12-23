package com.tinypay.payments;

import java.time.Duration;
import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("payments")
public record PaymentsProperties(String jwtSecret, String fingerprintKey, String merchantServiceUrl,
                                 Duration orderTtl, Duration authTtl, long maxOrderAmount,
                                 Bank bank, Vault vault, Upi upi, Inquiry inquiry, Risk risk) {

    public record Bank(String url, String apiKey, String callbackSecret, Duration timeout) {}

    public record Vault(String url, String username, String password, String encryptionKey) {}

    public record Upi(Duration expiry) {}

    /** @param backoff wait before each successive status inquiry; the last value repeats */
    public record Inquiry(List<Duration> backoff, Duration stuckAfter, Duration notFoundAfter) {

        public Duration delay(int attempt) {
            return backoff.get(Math.min(attempt, backoff.size() - 1));
        }
    }

    public record Risk(int maxCardAttempts, int maxIpAttempts) {}
}
