package com.nightwatch.rule.model;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.List;

/** A rule condition tree (Rule Language §1.3). */
public sealed interface Condition {
    /** Comparison of one fact with a value; {@code value} is JSON null for is_missing. */
    record Leaf(String fact, String op, JsonNode value) implements Condition {}

    record All(List<Condition> children) implements Condition {}

    record Any(List<Condition> children) implements Condition {}

    record Not(Condition child) implements Condition {}
}
