package com.tinypay.webhooks;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tinypay.common.events.Event;
import com.tinypay.common.events.Topics;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** Turns internal events into webhook deliveries, one per subscribed endpoint. */
@Component
public class EventListener {

    private final EndpointClient endpoints;
    private final JdbcClient jdbc;
    private final ObjectMapper json;
    private final TransactionTemplate tx;

    public EventListener(EndpointClient endpoints, JdbcClient jdbc, ObjectMapper json,
            PlatformTransactionManager transactions) {
        this.endpoints = endpoints;
        this.jdbc = jdbc;
        this.json = json;
        this.tx = new TransactionTemplate(transactions);
    }

    @KafkaListener(topics = {Topics.PAYMENT_AUTHORIZED, Topics.PAYMENT_CAPTURED, Topics.PAYMENT_FAILED,
            Topics.PAYMENT_VOIDED, Topics.ORDER_PAID, Topics.REFUND_PROCESSED, Topics.REFUND_FAILED,
            Topics.SETTLEMENT_PROCESSED})
    void on(String message) {
        Event event;
        String payload;
        try {
            event = json.readValue(message, Event.class);
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("id", event.id());
            body.put("type", event.type());
            body.put("created_at", event.createdAt());
            body.put("data", event.data());
            payload = json.writeValueAsString(body);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("Unreadable event", e);
        }
        List<EndpointClient.Endpoint> targets = endpoints.of(event.merchantId()).stream()
                .filter(e -> e.events().contains(event.type())).toList();
        if (targets.isEmpty()) {
            return;
        }
        tx.executeWithoutResult(status -> {
            jdbc.sql("INSERT INTO webhook_events (id, merchant_id, type, payload) VALUES (?, ?, ?, ?) "
                    + "ON CONFLICT DO NOTHING").params(event.id(), event.merchantId(), event.type(), payload).update();
            for (EndpointClient.Endpoint target : targets) {
                jdbc.sql("INSERT INTO webhook_deliveries (event_id, endpoint_id, merchant_id) VALUES (?, ?, ?) "
                        + "ON CONFLICT DO NOTHING").params(event.id(), target.id(), event.merchantId()).update();
            }
        });
    }
}
