package com.nightwatch.feature;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.Optional;

/** event.<dotted.path> lookup (Rule Language §1.5 item 1). Absent, null or array -> missing. */
public final class EventFacts {
    private EventFacts() {}

    public static Optional<JsonNode> get(ObjectNode event, String fact) {
        if (!fact.startsWith("event.")) return Optional.empty();
        JsonNode n = event;
        for (String part : fact.substring("event.".length()).split("\\.", -1)) {
            if (n == null || !n.isObject() || part.isEmpty()) return Optional.empty();
            n = n.get(part);
        }
        if (n == null || n.isNull() || n.isContainerNode()) return Optional.empty();
        return Optional.of(n);
    }

    /** Placeholder factory until the feature engine exists: event.* only. */
    public static FactResolverFactory eventOnlyFactory() {
        return (session, event, type) -> name -> get(event, name);
    }
}
