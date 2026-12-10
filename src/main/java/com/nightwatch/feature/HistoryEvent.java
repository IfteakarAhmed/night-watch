package com.nightwatch.feature;

import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.OffsetDateTime;

/** One processed event of the night, with its ts as epoch seconds. */
public record HistoryEvent(long seq, String type, ObjectNode event, long epochSec) {
    public static HistoryEvent of(ObjectNode event) {
        return new HistoryEvent(event.get("seq").asLong(), event.get("type").asText(), event,
                OffsetDateTime.parse(event.get("ts").asText()).toEpochSecond());
    }
}
