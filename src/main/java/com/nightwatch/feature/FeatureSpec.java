package com.nightwatch.feature;

import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.Set;
import java.util.function.Predicate;

/**
 * One row of the keyword table (Rule Language §2).
 * windowMin < 0 means "all night". field is the aggregated field (amount, agent_id, memo, ...), null for COUNT/MINS_SINCE.
 */
public record FeatureSpec(String name, Set<String> types, String keyPath, int windowMin,
                          Predicate<ObjectNode> filter, Agg agg, String field, boolean currentCounts) {
    public enum Agg { COUNT, SUM, MAX, DISTINCT, LAST, MINS_SINCE }

    /** Value when nothing qualifies: 0 for COUNT/SUM/DISTINCT, missing for the rest. */
    public boolean emptyIsZero() {
        return agg == Agg.COUNT || agg == Agg.SUM || agg == Agg.DISTINCT;
    }
}
