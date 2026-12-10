package com.nightwatch.rule.model;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.ArrayList;
import java.util.List;

/** Parses and prints the compiled-rule JSON form of Rule Language §1.1. */
public final class CompiledRuleJson {
    private static final JsonNodeFactory F = JsonNodeFactory.instance;

    private CompiledRuleJson() {}

    public static Condition parseCondition(JsonNode n) {
        if (n == null || !n.isObject()) throw new IllegalArgumentException("condition must be an object");
        if (n.has("all")) return new Condition.All(parseList(n.get("all")));
        if (n.has("any")) return new Condition.Any(parseList(n.get("any")));
        if (n.has("not")) return new Condition.Not(parseCondition(n.get("not")));
        if (!n.hasNonNull("fact") || !n.hasNonNull("op")) throw new IllegalArgumentException("leaf needs fact and op");
        JsonNode v = n.has("value") ? n.get("value") : F.nullNode();
        return new Condition.Leaf(n.get("fact").asText(), n.get("op").asText(), v);
    }

    private static List<Condition> parseList(JsonNode arr) {
        if (arr == null || !arr.isArray()) throw new IllegalArgumentException("expected array");
        List<Condition> out = new ArrayList<>();
        for (JsonNode c : arr) out.add(parseCondition(c));
        return out;
    }

    public static Outcome parseOutcome(JsonNode n) {
        Decision d = Decision.valueOf(n.get("decision").asText());
        return new Outcome(d, n.get("reason").asText(), n.path("freeze").asBoolean(false));
    }

    /** Parses {id, when, then, stop}; priority and enabled come from the ruleset JSON, so they are passed in. */
    public static CompiledRule parseRule(JsonNode n, int priority, boolean enabled) {
        return new CompiledRule(n.get("id").asText(), priority, enabled,
                parseCondition(n.get("when")), parseOutcome(n.get("then")), n.path("stop").asBoolean(false));
    }

    public static CompiledRule parseRule(JsonNode n) {
        return parseRule(n, n.path("priority").asInt(0), n.path("enabled").asBoolean(true));
    }

    public static JsonNode toJson(Condition c) {
        ObjectNode o = F.objectNode();
        switch (c) {
            case Condition.Leaf l -> {
                o.put("fact", l.fact());
                o.put("op", l.op());
                o.set("value", l.value() == null ? F.nullNode() : l.value());
            }
            case Condition.All a -> o.set("all", toArray(a.children()));
            case Condition.Any a -> o.set("any", toArray(a.children()));
            case Condition.Not n -> o.set("not", toJson(n.child()));
        }
        return o;
    }

    private static ArrayNode toArray(List<Condition> list) {
        ArrayNode a = F.arrayNode();
        for (Condition c : list) a.add(toJson(c));
        return a;
    }

    public static JsonNode toJson(CompiledRule r) {
        ObjectNode o = F.objectNode();
        o.put("id", r.id());
        o.set("when", toJson(r.when()));
        ObjectNode t = o.putObject("then");
        t.put("decision", r.then().decision().name());
        t.put("reason", r.then().reason());
        t.put("freeze", r.then().freeze());
        o.put("stop", r.stop());
        return o;
    }

    public static String print(ObjectMapper mapper, CompiledRule r) throws Exception {
        return mapper.writeValueAsString(toJson(r));
    }
}
