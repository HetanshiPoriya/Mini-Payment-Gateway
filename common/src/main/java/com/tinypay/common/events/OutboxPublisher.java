package com.tinypay.common.events;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Moves outbox rows to Kafka. An advisory lock keeps a single publisher active per service, which
 * preserves event order. A crash between the send and the update sends the batch again, so delivery
 * is at least once and every consumer has to be idempotent.
 */
public class OutboxPublisher {

    private static final int BATCH = 200;

    private final JdbcClient jdbc;
    private final KafkaTemplate<String, String> kafka;
    private final TransactionTemplate tx;

    public OutboxPublisher(JdbcClient jdbc, KafkaTemplate<String, String> kafka, TransactionTemplate tx) {
        this.jdbc = jdbc;
        this.kafka = kafka;
        this.tx = tx;
    }

    record Row(long id, String topic, String eventKey, String payload, String traceParent) {}

    @Scheduled(fixedDelayString = "${tinypay.outbox.poll-ms:200}")
    public void publish() {
        while (Integer.valueOf(BATCH).equals(tx.execute(status -> publishBatch()))) {
            // a full batch means there is probably more waiting
        }
    }

    private int publishBatch() {
        // The lock key is derived from the schema, so services sharing a database do not block each other.
        boolean locked = jdbc.sql("SELECT pg_try_advisory_xact_lock(hashtext(current_schema() || '.outbox'))")
                .query(Boolean.class).single();
        if (!locked) {
            return 0;
        }
        List<Row> rows = jdbc.sql("""
                SELECT id, topic, event_key, payload, trace_parent FROM outbox
                WHERE published_at IS NULL ORDER BY id LIMIT ?""")
                .param(BATCH).query(Row.class).list();
        if (rows.isEmpty()) {
            return 0;
        }
        List<CompletableFuture<?>> sends = new ArrayList<>();
        for (Row row : rows) {
            ProducerRecord<String, String> record =
                    new ProducerRecord<>(row.topic(), row.eventKey(), row.payload());
            if (row.traceParent() != null) {
                record.headers().add("traceparent", row.traceParent().getBytes(StandardCharsets.UTF_8));
            }
            sends.add(kafka.send(record));
        }
        CompletableFuture.allOf(sends.toArray(CompletableFuture[]::new)).orTimeout(20, TimeUnit.SECONDS).join();
        jdbc.sql("UPDATE outbox SET published_at = now() WHERE id IN (:ids)")
                .param("ids", rows.stream().map(Row::id).toList()).update();
        return rows.size();
    }

    @Scheduled(cron = "0 15 * * * *")
    public void cleanUp() {
        jdbc.sql("DELETE FROM outbox WHERE published_at < now() - interval '7 days'").update();
    }
}
