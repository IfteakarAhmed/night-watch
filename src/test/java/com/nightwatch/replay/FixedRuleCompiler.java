package com.nightwatch.replay;

import com.fasterxml.jackson.databind.JsonNode;
import com.nightwatch.rule.RuleCompiler;
import com.nightwatch.rule.StubRuleCompiler;
import com.nightwatch.rule.model.CompiledRule;
import com.nightwatch.rule.model.CompiledRuleJson;
import com.nightwatch.rule.model.CompiledRuleset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

/** TEST ONLY: "compiles" by looking up hand-written compiled rules by id; id/priority/enabled from the ruleset. */
public class FixedRuleCompiler implements RuleCompiler {
    private final Map<String, JsonNode> compiledById;

    public FixedRuleCompiler(Map<String, JsonNode> compiledById) {
        this.compiledById = compiledById;
    }

    @Override
    public CompletableFuture<CompiledRuleset> compile(JsonNode rulesetJson) {
        CompiledRuleset def = StubRuleCompiler.defaultOnly(rulesetJson);
        List<CompiledRule> rules = new ArrayList<>();
        for (JsonNode r : rulesetJson.path("rules")) {
            JsonNode c = compiledById.get(r.get("id").asText());
            if (c == null) throw new IllegalStateException("no compiled form for " + r.get("id"));
            rules.add(CompiledRuleJson.parseRule(c, r.get("priority").asInt(), r.get("enabled").asBoolean()));
        }
        return CompletableFuture.completedFuture(
                new CompiledRuleset(def.version(), def.defaultDecision(), def.defaultReason(), rules));
    }
}
