package com.nightwatch.rule;

import com.fasterxml.jackson.databind.JsonNode;
import com.nightwatch.rule.model.CompiledRuleset;
import com.nightwatch.rule.model.Decision;
import java.util.concurrent.CompletableFuture;

/** Placeholder until the LLM compiler exists: keeps only the default decision, no rules. */
public class StubRuleCompiler implements RuleCompiler {
    @Override
    public CompletableFuture<CompiledRuleset> compile(JsonNode rulesetJson) {
        return CompletableFuture.completedFuture(defaultOnly(rulesetJson));
    }

    /** The ruleset's version and default with no rules (also the fallback when compilation fails). */
    public static CompiledRuleset defaultOnly(JsonNode rulesetJson) {
        String version = rulesetJson.path("version").asText("");
        JsonNode def = rulesetJson.path("default");
        Decision d = Decision.APPROVE;
        try {
            d = Decision.valueOf(def.path("decision").asText("APPROVE"));
        } catch (IllegalArgumentException ignored) {
            // keep APPROVE
        }
        return CompiledRuleset.defaultOnly(version, d, def.path("reason").asText("NONE"));
    }
}
