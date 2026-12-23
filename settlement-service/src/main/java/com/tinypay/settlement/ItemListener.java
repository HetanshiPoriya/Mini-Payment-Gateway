package com.tinypay.settlement;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tinypay.common.events.Event;
import com.tinypay.common.events.Topics;
import java.time.Instant;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

/** Collects captured payments and processed refunds as they happen, ready for the nightly run. */
@Component
public class ItemListener {

    private final JdbcClient jdbc;
    private final ObjectMapper json;

    public ItemListener(JdbcClient jdbc, ObjectMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    @KafkaListener(topics = {Topics.PAYMENT_CAPTURED, Topics.REFUND_PROCESSED})
    void on(String message) {
        Event event;
        try {
            event = json.readValue(message, Event.class);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("Unreadable event", e);
        }
        boolean payment = event.type().equals(Topics.PAYMENT_CAPTURED);
        JsonNode item = event.data().get(payment ? "payment" : "refund");
        long at = item.get(payment ? "captured_at" : "processed_at").asLong();
        jdbc.sql("INSERT INTO settleable_items (item_type, item_id, merchant_id, amount, fee, gst, day) "
                + "VALUES (?, ?, ?, ?, ?, ?, ?) ON CONFLICT DO NOTHING")
                .params(payment ? "PAYMENT" : "REFUND", item.get("id").asText(), event.merchantId(),
                        item.get("amount").asLong(), item.path("fee").asLong(), item.path("gst").asLong(),
                        Instant.ofEpochSecond(at).atZone(SettlementApplication.INDIA).toLocalDate())
                .update();
    }
}
