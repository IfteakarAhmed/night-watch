package com.nightwatch.validate;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

/** The one ObjectMapper used for events: big integers, no trailing tokens. */
public final class Json {
    public static final ObjectMapper MAPPER = new ObjectMapper()
            .enable(DeserializationFeature.USE_BIG_INTEGER_FOR_INTS)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

    private Json() {}

    /** Parses the body; anything that is not one JSON object -> 400 MALFORMED_JSON. */
    public static ObjectNode parseObject(String body) {
        if (body == null || body.isBlank()) throw ValidationException.bad("MALFORMED_JSON");
        try {
            JsonNode n = MAPPER.readTree(body);
            if (n instanceof ObjectNode o) return o;
        } catch (Exception ignored) {
            // fall through
        }
        throw ValidationException.bad("MALFORMED_JSON");
    }

    /** Copy of the event without received_at, used to compare duplicate deliveries. */
    public static ObjectNode withoutReceivedAt(ObjectNode event) {
        ObjectNode c = event.deepCopy();
        c.remove("received_at");
        return c;
    }

    public static String write(JsonNode n) {
        try {
            return MAPPER.writeValueAsString(n);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
