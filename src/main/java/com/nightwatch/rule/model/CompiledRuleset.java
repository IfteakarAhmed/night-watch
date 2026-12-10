package com.nightwatch.rule.model;

import java.util.List;

public record CompiledRuleset(String version, Decision defaultDecision, String defaultReason, List<CompiledRule> rules) {
    /** A ruleset with no rules: every event gets the default. */
    public static CompiledRuleset defaultOnly(String version, Decision decision, String reason) {
        return new CompiledRuleset(version, decision, reason, List.of());
    }
}
