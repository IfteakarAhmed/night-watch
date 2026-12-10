package com.nightwatch.rule;

import com.nightwatch.feature.FactResolver;
import com.nightwatch.rule.model.CompiledRuleset;

public interface RuleEngine {
    RuleResult evaluate(CompiledRuleset rs, FactResolver facts);
}
