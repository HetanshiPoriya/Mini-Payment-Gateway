package com.booknook;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;

/** A made-up bookshop that uses TinyPay exactly as an outside merchant would: only its public API. */
@SpringBootApplication
@ConfigurationPropertiesScan
public class BookNookApplication {

    public static void main(String[] args) {
        SpringApplication.run(BookNookApplication.class, args);
    }

    @ConfigurationProperties("booknook")
    public record ShopProperties(String apiUrl, String checkoutUrl, String publicUrl, String webhookUrl, String email,
                                 String password) {}
}
