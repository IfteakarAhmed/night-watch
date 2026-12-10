package com.nightwatch.rule;

import com.nightwatch.feature.FactResolver;
import com.nightwatch.rule.model.CompiledRuleset;
import java.util.List;
import java.util.Map;

/** Placeholder until the real engine exists: always the ruleset default, no matches, no facts. */
public class StubRuleEngine implements RuleEngine {
    @Override
    public RuleResult evaluate(CompiledRuleset rs, FactResolver facts) {
        return new RuleResult(rs.defaultDecision(), List.of(rs.defaultReason()), List.of(), false, Map.of());
    }
}
