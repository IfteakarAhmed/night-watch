package com.nightwatch.feature;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * Computes any FeatureSpec from the night's history (Rule Language §1.6). History = events processed before the
 * current one, in seq order; the current event is added virtually only when the spec says it counts.
 */
public final class FeatureEngine {
    private static final JsonNodeFactory F = JsonNodeFactory.instance;

    private FeatureEngine() {}

    public static Optional<JsonNode> compute(FeatureSpec spec, List<HistoryEvent> history, HistoryEvent current) {
        JsonNode key = Values.path(current.event(), spec.keyPath());
        if (key == null) return Optional.empty(); // current event has no value at the key

        List<HistoryEvent> hits = new ArrayList<>();
        for (HistoryEvent h : history) {
            if (qualifies(spec, h, key) && inWindow(spec, h, current)) hits.add(h);
        }
        if (spec.currentCounts() && qualifies(spec, current, key)) hits.add(current);
        return aggregate(spec, hits, current);
    }

    private static boolean qualifies(FeatureSpec spec, HistoryEvent h, JsonNode key) {
        return spec.types().contains(h.type())
                && Values.same(Values.path(h.event(), spec.keyPath()), key)
                && spec.filter().test(h.event());
    }

    /** ts in [t - W minutes, t], both ends included. */
    private static boolean inWindow(FeatureSpec spec, HistoryEvent h, HistoryEvent current) {
        if (spec.windowMin() < 0) return true;
        long t = current.epochSec();
        return h.epochSec() >= t - spec.windowMin() * 60L && h.epochSec() <= t;
    }

    private static Optional<JsonNode> aggregate(FeatureSpec spec, List<HistoryEvent> hits, HistoryEvent current) {
        switch (spec.agg()) {
            case COUNT:
                return Optional.of(F.numberNode(hits.size()));
            case SUM: {
                BigInteger sum = BigInteger.ZERO;
                for (HistoryEvent h : hits) {
                    JsonNode v = Values.path(h.event(), spec.field());
                    if (v != null && v.isIntegralNumber()) sum = sum.add(v.bigIntegerValue());
                }
                return Optional.of(F.numberNode(sum));
            }
            case MAX: {
                BigInteger max = null;
                for (HistoryEvent h : hits) {
                    JsonNode v = Values.path(h.event(), spec.field());
                    if (v != null && v.isIntegralNumber() && (max == null || v.bigIntegerValue().compareTo(max) > 0)) {
                        max = v.bigIntegerValue();
                    }
                }
                return max == null ? Optional.empty() : Optional.of(F.numberNode(max));
            }
            case DISTINCT: {
                Set<String> seen = new HashSet<>();
                for (HistoryEvent h : hits) {
                    JsonNode v = Values.path(h.event(), spec.field());
                    if (v != null) seen.add(Values.canonical(v));
                }
                return Optional.of(F.numberNode(seen.size()));
            }
            case LAST: {
                if (hits.isEmpty()) return Optional.empty();
                // latest qualifying event only; no fallback to older ones
                return Optional.ofNullable(Values.path(hits.get(hits.size() - 1).event(), spec.field()));
            }
            case MINS_SINCE: {
                if (hits.isEmpty()) return Optional.empty();
                long secs = current.epochSec() - hits.get(hits.size() - 1).epochSec();
                return Optional.of(F.numberNode(Math.floorDiv(secs, 60)));
            }
            default:
                return Optional.empty();
        }
    }
}
