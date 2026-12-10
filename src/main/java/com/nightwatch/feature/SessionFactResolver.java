package com.nightwatch.feature;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.nightwatch.session.Session;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Facts for one event that reached the rule engine: event.*, built-ins, f.*. Computed lazily from the
 * session's full history (never cached across events or rulesets), memoized for this event only.
 */
public final class SessionFactResolver implements FactResolver {
    private final Session session;
    private final HistoryEvent current;
    private final List<HistoryEvent> history;
    private final Map<String, Optional<JsonNode>> memo = new HashMap<>();

    public SessionFactResolver(Session session, ObjectNode event) {
        this.session = session;
        this.current = HistoryEvent.of(event);
        this.history = session.history;
    }

    public static FactResolverFactory factory() {
        return (session, event, type) -> new SessionFactResolver(session, event);
    }

    @Override
    public Optional<JsonNode> get(String name) {
        return memo.computeIfAbsent(name, this::resolve);
    }

    private Optional<JsonNode> resolve(String name) {
        if (name.startsWith("event.")) return EventFacts.get(current.event(), name);
        if (BuiltinFacts.NAMES.contains(name)) return BuiltinFacts.get(name, current, history, session.ledger);
        FeatureSpec spec = FeatureCatalog.get(name);
        if (spec != null) return FeatureEngine.compute(spec, history, current);
        return Optional.empty(); // undefined -> missing; never computed
    }
}
