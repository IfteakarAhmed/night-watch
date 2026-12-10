package com.nightwatch.rule;

import com.fasterxml.jackson.databind.JsonNode;
import com.nightwatch.rule.model.CompiledRuleset;
import java.util.concurrent.CompletableFuture;

/** Turns the ruleset JSON (version, default, rules[] with English text) into a CompiledRuleset. */
public interface RuleCompiler {
    CompletableFuture<CompiledRuleset> compile(JsonNode rulesetJson);
}
