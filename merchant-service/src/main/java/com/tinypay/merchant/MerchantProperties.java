package com.tinypay.merchant;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("merchant")
public record MerchantProperties(String jwtSecret, String encryptionKey, String adminEmail, String adminPassword,
                                 Duration kycAutoApproveAfter, boolean secureCookies) {}
