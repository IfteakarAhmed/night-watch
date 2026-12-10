package com.nightwatch.rule;

import com.fasterxml.jackson.databind.JsonNode;
import com.nightwatch.rule.model.CompiledRule;
import com.nightwatch.rule.model.CompiledRuleset;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * The JSON parts of a ruleset (version, default, id, priority, enabled) are taken from the ruleset JSON,
 * never from the compiler. Priorities may exceed 32 bits (Rule Language §1.4), so the exact order
 * (priority as BigInteger, then id by code point) is turned into an int rank stored as the rule's priority.
 */
public final class RulesetJson {
    private RulesetJson() {}

    public static CompiledRuleset applyJsonFields(CompiledRuleset compiled, JsonNode rulesetJson) {
        CompiledRuleset def = StubRuleCompiler.defaultOnly(rulesetJson);
        List<JsonNode> declared = new ArrayList<>();
        rulesetJson.path("rules").forEach(declared::add);
        declared.sort(Comparator.comparing((JsonNode r) -> priority(r))
                .thenComparing(r -> r.path("id").asText(), DefaultRuleEngine::compareCodePoints));
        Map<String, Integer> rank = new HashMap<>();
        Map<String, Boolean> enabled = new HashMap<>();
        for (int i = 0; i < declared.size(); i++) {
            String id = declared.get(i).path("id").asText();
            rank.putIfAbsent(id, i);
            enabled.putIfAbsent(id, declared.get(i).path("enabled").asBoolean(true));
        }
        List<CompiledRule> rules = new ArrayList<>();
        for (CompiledRule r : compiled.rules()) {
            Integer k = rank.get(r.id());
            if (k == null) continue; // not a rule of this ruleset
            rules.add(new CompiledRule(r.id(), k, enabled.get(r.id()), r.when(), r.then(), r.stop()));
        }
        return new CompiledRuleset(def.version(), def.defaultDecision(), def.defaultReason(), rules);
    }

    private static BigInteger priority(JsonNode r) {
        JsonNode p = r.path("priority");
        return p.isIntegralNumber() ? p.bigIntegerValue() : BigInteger.ZERO;
    }
}
