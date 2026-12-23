package com.tinypay.settlement;

import java.time.Duration;
import java.time.ZoneId;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;

@SpringBootApplication
@ConfigurationPropertiesScan
public class SettlementApplication {

    public static final ZoneId INDIA = ZoneId.of("Asia/Kolkata");

    public static void main(String[] args) {
        SpringApplication.run(SettlementApplication.class, args);
    }

    @ConfigurationProperties("settlement")
    public record SettlementProperties(String merchantServiceUrl, String paymentsServiceUrl, String bankUrl,
                                       String bankApiKey, Duration bankTimeout) {}
}
