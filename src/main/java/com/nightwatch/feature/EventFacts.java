package com.nightwatch.feature;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.Optional;

/** event.<dotted.path> lookup (Rule Language §1.5 item 1). Absent, null or array -> missing; "" is present. */
public final class EventFacts {
    private EventFacts() {}

    public static Optional<JsonNode> get(ObjectNode event, String fact) {
        if (!fact.startsWith("event.")) return Optional.empty();
        return Optional.ofNullable(Values.path(event, fact.substring("event.".length())));
    }

    /** event.* only (used by tests that do not need features). */
    public static FactResolverFactory eventOnlyFactory() {
        return (session, event, type) -> name -> get(event, name);
    }
}
