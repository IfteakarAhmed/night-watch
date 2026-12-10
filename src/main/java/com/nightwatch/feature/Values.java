package com.nightwatch.feature;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

/** JSON value helpers shared by features and the evaluator. Types are strict: booleans are not numbers. */
public final class Values {
    private Values() {}

    /** Value at a dotted path; absent, null or container -> null (missing). */
    public static JsonNode path(JsonNode root, String dotted) {
        JsonNode n = root;
        for (String part : dotted.split("\\.", -1)) {
            if (n == null || !n.isObject() || part.isEmpty()) return null;
            n = n.get(part);
        }
        if (n == null || n.isNull() || n.isContainerNode()) return null;
        return n;
    }

    public static JsonNode path(ObjectNode event, String dotted) {
        return path((JsonNode) event, dotted);
    }

    /** JSON equality with strict types: number==number by value, string==string, boolean==boolean. */
    public static boolean same(JsonNode a, JsonNode b) {
        if (a == null || b == null) return false;
        if (a.isNumber() && b.isNumber()) return a.decimalValue().compareTo(b.decimalValue()) == 0;
        if (a.isTextual() && b.isTextual()) return a.textValue().equals(b.textValue());
        if (a.isBoolean() && b.isBoolean()) return a.booleanValue() == b.booleanValue();
        if (a.isNull() && b.isNull()) return true;
        return a.getNodeType() == b.getNodeType() && a.equals(b);
    }

    /** A key such that canonical(a).equals(canonical(b)) iff same(a, b). Used for DISTINCT. */
    public static String canonical(JsonNode v) {
        if (v.isNumber()) return "n:" + v.decimalValue().stripTrailingZeros().toPlainString();
        if (v.isTextual()) return "s:" + v.textValue();
        if (v.isBoolean()) return "b:" + v.booleanValue();
        return "o:" + v.getNodeType() + ":" + v;
    }
}
