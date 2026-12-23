package com.tinypay.common.events;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.annotation.JsonNaming;
import java.util.UUID;

/** Envelope of every Kafka event. The ID is assigned once, in the outbox, so consumers can dedupe on it. */
@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
public record Event(String id, String type, long createdAt, UUID merchantId, JsonNode data) {}
