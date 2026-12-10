package com.nightwatch.rule;

import com.fasterxml.jackson.databind.JsonNode;
import com.nightwatch.feature.FactResolver;
import com.nightwatch.feature.Values;
import com.nightwatch.rule.model.Condition;
import java.text.Normalizer;
import java.util.Locale;
import java.util.Optional;

/**
 * Rule Language §1.3–1.4. Every condition is strictly true or false, never throws.
 * Missing/null fact or a type the operator does not accept -> leaf is false (also for neq, not_in);
 * the only exception is is_missing.
 */
public final class Evaluator {
    private Evaluator() {}

    public static boolean eval(Condition c, FactResolver facts) {
        return switch (c) {
            case Condition.All a -> a.children().stream().allMatch(ch -> eval(ch, facts));
            case Condition.Any a -> a.children().stream().anyMatch(ch -> eval(ch, facts));
            case Condition.Not n -> !eval(n.child(), facts);
            case Condition.Leaf l -> leaf(l, facts);
        };
    }

    static boolean leaf(Condition.Leaf l, FactResolver facts) {
        Optional<JsonNode> got;
        try {
            got = facts.get(l.fact());
        } catch (RuntimeException ex) {
            got = Optional.empty();
        }
        JsonNode fact = got.filter(v -> !v.isNull()).orElse(null);
        if (l.op().equals("is_missing")) return fact == null;
        if (fact == null) return false;
        return compare(l.op(), fact, l.value());
    }

    static boolean compare(String op, JsonNode fact, JsonNode value) {
        if (value == null) return false;
        return switch (op) {
            case "eq" -> sameType(fact, value) && Values.same(fact, value);
            case "neq" -> sameType(fact, value) && !Values.same(fact, value);
            case "gt" -> numeric(fact, value) && cmp(fact, value) > 0;
            case "gte" -> numeric(fact, value) && cmp(fact, value) >= 0;
            case "lt" -> numeric(fact, value) && cmp(fact, value) < 0;
            case "lte" -> numeric(fact, value) && cmp(fact, value) <= 0;
            case "in" -> value.isArray() && containsElement(value, fact);
            case "not_in" -> value.isArray() && !containsElement(value, fact);
            case "contains_any" -> containsAny(fact, value);
            default -> false;
        };
    }

    /** Same JSON type: number/number, string/string, boolean/boolean. */
    static boolean sameType(JsonNode a, JsonNode b) {
        return (a.isNumber() && b.isNumber()) || (a.isTextual() && b.isTextual()) || (a.isBoolean() && b.isBoolean());
    }

    private static boolean numeric(JsonNode a, JsonNode b) {
        return a.isNumber() && b.isNumber();
    }

    private static int cmp(JsonNode a, JsonNode b) {
        return a.decimalValue().compareTo(b.decimalValue());
    }

    /** An element of a different type never equals the fact. */
    private static boolean containsElement(JsonNode array, JsonNode fact) {
        for (JsonNode el : array) {
            if (sameType(fact, el) && Values.same(fact, el)) return true;
        }
        return false;
    }

    private static boolean containsAny(JsonNode fact, JsonNode value) {
        if (!fact.isTextual() || !value.isArray()) return false;
        String hay = fold(fact.textValue());
        for (JsonNode el : value) {
            if (el.isTextual() && hay.contains(fold(el.textValue()))) return true;
        }
        return false;
    }

    static String fold(String s) {
        return Normalizer.normalize(s, Normalizer.Form.NFC).toLowerCase(Locale.ROOT);
    }
}
