package com.tinypay.mockbank;

import java.time.Duration;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;
import org.springframework.scheduling.annotation.EnableScheduling;

@SpringBootApplication
@ConfigurationPropertiesScan
@EnableScheduling
public class MockBankApplication {

    public static void main(String[] args) {
        SpringApplication.run(MockBankApplication.class, args);
    }

    @ConfigurationProperties("bank")
    public record BankProperties(String callbackUrl, String callbackSecret, Duration timeoutHold,
                                 double randomDeclineRate, double randomTimeoutRate,
                                 Duration upiMinDelay, Duration upiMaxDelay) {}
}
