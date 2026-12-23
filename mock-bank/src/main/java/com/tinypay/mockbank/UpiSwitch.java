package com.tinypay.mockbank;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tinypay.common.Hmac;
import com.tinypay.mockbank.BankLedger.Txn;
import com.tinypay.mockbank.MockBankApplication.BankProperties;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Plays the customer's UPI app: decides on due requests and tells TinyPay with a signed callback.
 * A lost callback is not retried, because TinyPay's status inquiry has to cope with that anyway.
 */
@Component
public class UpiSwitch {

    private static final Logger log = LoggerFactory.getLogger(UpiSwitch.class);

    private final BankLedger ledger;
    private final BankProperties properties;
    private final ObjectMapper json;
    private final HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(2)).build();

    public UpiSwitch(BankLedger ledger, BankProperties properties, ObjectMapper json) {
        this.ledger = ledger;
        this.properties = properties;
        this.json = json;
    }

    @Scheduled(fixedDelay = 500)
    public void settle() {
        ledger.expireUpi();
        for (Txn txn : ledger.settleDueUpi()) {
            callback(txn);
        }
    }

    private void callback(Txn txn) {
        try {
            String body = json.writeValueAsString(txn);
            String timestamp = Long.toString(Instant.now().getEpochSecond());
            HttpRequest request = HttpRequest.newBuilder(URI.create(properties.callbackUrl()))
                    .timeout(Duration.ofSeconds(5))
                    .header("Content-Type", "application/json")
                    .header("X-Bank-Timestamp", timestamp)
                    .header("X-Bank-Signature", Hmac.sha256Hex(properties.callbackSecret(), timestamp + "." + body))
                    .POST(HttpRequest.BodyPublishers.ofString(body)).build();
            http.sendAsync(request, HttpResponse.BodyHandlers.discarding()).whenComplete((response, e) -> {
                if (e != null || response.statusCode() >= 300) {
                    log.warn("UPI callback for {} was not accepted: {}", txn.reference(),
                            e != null ? e.toString() : response.statusCode());
                }
            });
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }
}
