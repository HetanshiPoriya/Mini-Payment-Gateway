package com.tinypay.common;

import java.util.Set;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/** @param privateHosts host names the webhook URL guard lets through although they are internal */
@ConfigurationProperties("tinypay")
public record CommonProperties(String internalToken, @DefaultValue Set<String> privateHosts) {}
