package com.tinypay.ledger;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tinypay.common.events.Event;
import com.tinypay.common.events.Topics;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

/** Repeated events are harmless: {@link LedgerService#post} ignores a source it has already posted. */
@Component
public class LedgerListener {

    private final LedgerService ledger;
    private final ObjectMapper json;

    public LedgerListener(LedgerService ledger, ObjectMapper json) {
        this.ledger = ledger;
        this.json = json;
    }

    @KafkaListener(topics = {Topics.PAYMENT_CAPTURED, Topics.REFUND_CREATED, Topics.REFUND_PROCESSED,
            Topics.REFUND_FAILED, Topics.SETTLEMENT_CREATED, Topics.SETTLEMENT_PROCESSED})
    void on(String message) {
        Event event;
        try {
            event = json.readValue(message, Event.class);
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalArgumentException("Unreadable event", e); // straight to the dead-letter topic
        }
        PostingRules.journalsFor(event).forEach(ledger::post);
    }
}
