package com.tinypay.webhooks;

import java.time.Duration;
import java.util.List;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;

@SpringBootApplication
@ConfigurationPropertiesScan
public class WebhookApplication {

    public static void main(String[] args) {
        SpringApplication.run(WebhookApplication.class, args);
    }

    @ConfigurationProperties("webhooks")
    public record WebhookProperties(String merchantServiceUrl, Duration timeout, List<Duration> backoff,
                                    int perMerchant, int maxInFlight) {}
}
