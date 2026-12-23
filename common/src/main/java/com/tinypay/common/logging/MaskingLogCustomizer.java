package com.tinypay.common.logging;

import ch.qos.logback.classic.spi.ILoggingEvent;
import com.tinypay.common.PanMasker;
import org.springframework.boot.json.JsonWriter;
import org.springframework.boot.logging.structured.StructuredLoggingJsonMembersCustomizer;

/** Masks card numbers in every string of every JSON log line, stack traces included. */
public class MaskingLogCustomizer implements StructuredLoggingJsonMembersCustomizer<ILoggingEvent> {

    @Override
    public void customize(JsonWriter.Members<ILoggingEvent> members) {
        members.applyingValueProcessor(
                JsonWriter.ValueProcessor.of(String.class, PanMasker::mask));
    }
}
