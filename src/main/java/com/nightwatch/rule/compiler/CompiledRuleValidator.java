package com.nightwatch.rule.compiler;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Strict check of one compiled item {key, when, then, stop} produced by an LLM. It checks the shape of
 * the language (Rule Language §1.1–1.4), not the meaning: ops, value types per op, decision/reason
 * enums, freeze only on DECLINE, nesting depth. Fact names are only checked for form, because a rule
 * may on purpose name something the keyword table does not define.
 */
final class CompiledRuleValidator {
    static final Set<String> OPS = Set.of("eq", "neq", "gt", "gte", "lt", "lte", "in", "not_in", "contains_any", "is_missing");
    static final Set<String> DECISIONS = Set.of("APPROVE", "HOLD", "DECLINE");
    static final Set<String> REASONS = Set.of("ACCOUNT_TAKEOVER", "MULE_ACTIVITY", "SOCIAL_ENGINEERING_SCAM",
            "CARD_TESTING", "DORMANT_REACTIVATION", "NONE");
    /** Spec: at most 5 levels of nesting. Counted leniently (leaf may sit one level below 5 groups). */
    static final int MAX_DEPTH = 6;
    private static final Pattern FACT = Pattern.compile("^[A-Za-z_][A-Za-z0-9_]*(\\.[A-Za-z0-9_+-]+)+$");

    private CompiledRuleValidator() {}

    /** Returns the problems of one item; empty means valid. */
    static List<String> validate(JsonNode item) {
        List<String> errors = new ArrayList<>();
        if (item == null || !item.isObject()) {
            errors.add("item is not an object");
            return errors;
        }
        if (!item.has("when")) errors.add("missing \"when\"");
        else condition(item.get("when"), 1, "when", errors);
        outcome(item.get("then"), errors);
        if (!item.path("stop").isBoolean()) errors.add("\"stop\" must be true or false");
        return errors;
    }

    private static void outcome(JsonNode then, List<String> errors) {
        if (then == null || !then.isObject()) {
            errors.add("\"then\" must be an object");
            return;
        }
        String d = then.path("decision").asText("");
        if (!then.path("decision").isTextual() || !DECISIONS.contains(d)) errors.add("then.decision must be one of " + DECISIONS);
        if (!then.path("reason").isTextual() || !REASONS.contains(then.path("reason").asText())) {
            errors.add("then.reason must be one of " + REASONS);
        }
        JsonNode f = then.get("freeze");
        if (f != null && !f.isNull() && !f.isBoolean()) errors.add("then.freeze must be true or false");
        if (f != null && f.isBoolean() && f.asBoolean() && !"DECLINE".equals(d)) {
            errors.add("then.freeze may be true only on DECLINE rules");
        }
    }

    private static void condition(JsonNode c, int depth, String path, List<String> errors) {
        if (depth > MAX_DEPTH) {
            errors.add(path + ": nested deeper than 5 levels");
            return;
        }
        if (c == null || !c.isObject()) {
            errors.add(path + ": a condition must be an object");
            return;
        }
        int forms = (c.has("all") ? 1 : 0) + (c.has("any") ? 1 : 0) + (c.has("not") ? 1 : 0) + (c.has("fact") ? 1 : 0);
        if (forms != 1) {
            errors.add(path + ": a condition must be exactly one of {fact,op,value}, {all:[...]}, {any:[...]}, {not:{...}}");
            return;
        }
        for (String group : List.of("all", "any")) {
            if (c.has(group)) {
                JsonNode arr = c.get(group);
                if (!arr.isArray()) {
                    errors.add(path + "." + group + " must be an array");
                    return;
                }
                for (int i = 0; i < arr.size(); i++) condition(arr.get(i), depth + 1, path + "." + group + "[" + i + "]", errors);
                return;
            }
        }
        if (c.has("not")) {
            condition(c.get("not"), depth + 1, path + ".not", errors);
            return;
        }
        leaf(c, path, errors);
    }

    private static void leaf(JsonNode c, String path, List<String> errors) {
        JsonNode fact = c.get("fact");
        if (!fact.isTextual() || !FACT.matcher(fact.asText()).matches()) {
            errors.add(path + ": \"fact\" must be a dotted keyword such as event.amount or f.out_count_10m");
        }
        String op = c.path("op").asText("");
        if (!c.path("op").isTextual() || !OPS.contains(op)) {
            errors.add(path + ": \"op\" must be one of " + OPS);
            return;
        }
        JsonNode v = c.get("value");
        switch (op) {
            case "gt", "gte", "lt", "lte" -> {
                if (v == null || !v.isIntegralNumber()) errors.add(path + ": " + op + " needs an integer value");
            }
            case "in", "not_in" -> {
                if (v == null || !v.isArray()) {
                    errors.add(path + ": " + op + " needs an array value");
                } else {
                    for (JsonNode e : v) if (!isScalar(e)) errors.add(path + ": " + op + " elements must be strings, integers, booleans or null");
                }
            }
            case "contains_any" -> {
                if (v == null || !v.isArray()) {
                    errors.add(path + ": contains_any needs an array of strings");
                } else {
                    for (JsonNode e : v) if (!e.isTextual()) errors.add(path + ": contains_any elements must be strings");
                }
            }
            case "eq", "neq" -> {
                if (v == null || !isScalar(v)) errors.add(path + ": " + op + " needs a string, integer, boolean or null value");
            }
            default -> { } // is_missing: value ignored
        }
    }

    /** Whole numbers only: every number of the rule language is an integer. */
    private static boolean isScalar(JsonNode v) {
        return v.isTextual() || v.isIntegralNumber() || v.isBoolean() || v.isNull();
    }
}
