package com.tinypay.merchant;

import com.tinypay.common.AesGcm;
import com.tinypay.common.Tokens;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;
import org.springframework.context.annotation.Bean;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;

@SpringBootApplication
@ConfigurationPropertiesScan
@EnableScheduling
public class MerchantApplication {

    public static void main(String[] args) {
        SpringApplication.run(MerchantApplication.class, args);
    }

    @Bean
    PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder();
    }

    @Bean
    AesGcm fieldEncryption(MerchantProperties properties) {
        return new AesGcm(properties.encryptionKey());
    }

    @Bean
    Tokens tokens(MerchantProperties properties) {
        return new Tokens(properties.jwtSecret());
    }
}
