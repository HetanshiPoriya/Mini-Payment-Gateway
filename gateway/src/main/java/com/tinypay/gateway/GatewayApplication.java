package com.tinypay.gateway;

import com.tinypay.common.Tokens;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;
import org.springframework.context.annotation.Bean;

@SpringBootApplication
@ConfigurationPropertiesScan
public class GatewayApplication {

    public static void main(String[] args) {
        SpringApplication.run(GatewayApplication.class, args);
    }

    @Bean
    Tokens tokens(GatewayProperties properties) {
        return new Tokens(properties.jwtSecret());
    }

    @ConfigurationProperties("gateway")
    public record GatewayProperties(String jwtSecret, String merchantServiceUrl, int keyRequestsPerMinute,
                                    int loginRequestsPerMinute, int checkoutRequestsPerMinute) {}
}
