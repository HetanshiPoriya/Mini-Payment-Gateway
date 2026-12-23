package com.tinypay.common.events;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tinypay.common.Ids;
import java.time.Instant;
import java.util.UUID;
import java.util.function.Supplier;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Transactional outbox: the event row commits or rolls back together with the state change it
 * describes. {@link OutboxPublisher} sends it to Kafka afterwards.
 */
public class Outbox {

    private final JdbcClient jdbc;
    private final ObjectMapper json;
    private final Supplier<String> traceParent;

    public Outbox(JdbcClient jdbc, ObjectMapper json, Supplier<String> traceParent) {
        this.jdbc = jdbc;
        this.json = json;
        this.traceParent = traceParent;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void save(String topic, String key, UUID merchantId, Object data) {
        Event event = new Event(Ids.of("evt"), topic, Instant.now().getEpochSecond(), merchantId,
                json.valueToTree(data));
        try {
            jdbc.sql("INSERT INTO outbox (topic, event_key, payload, trace_parent) VALUES (?, ?, ?, ?)")
                    .params(topic, key, json.writeValueAsString(event), traceParent.get())
                    .update();
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }
}
