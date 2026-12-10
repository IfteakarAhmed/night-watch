package com.nightwatch.rule;

import static org.junit.jupiter.api.Assertions.*;

import com.nightwatch.rule.model.CompiledRule;
import com.nightwatch.rule.model.CompiledRuleJson;
import com.nightwatch.rule.model.CompiledRuleset;
import com.nightwatch.rule.model.Decision;
import com.nightwatch.validate.Json;
import java.util.List;
import org.junit.jupiter.api.Test;

class RulesetJsonTest {
    static CompiledRule rule(String id) {
        // what a compiler might hand back: priority truncated to int, enabled wrong
        return CompiledRuleJson.parseRule(Json.parseObject("{\"id\":\"" + id + "\",\"when\":{\"all\":[]},"
                + "\"then\":{\"decision\":\"HOLD\",\"reason\":\"NONE\"},\"stop\":false}"), 0, true);
    }

    @Test
    void exactPriorityBeyond64BitsThenIdOrder() {
        var json = Json.parseObject("""
            {"version":"V9","default":{"decision":"HOLD","reason":"MULE_ACTIVITY"},"rules":[
              {"id":"huge","priority":99999999999999999999999,"enabled":true,"text":"x"},
              {"id":"big","priority":4294967296,"enabled":true,"text":"x"},
              {"id":"b","priority":5,"enabled":false,"text":"x"},
              {"id":"a","priority":5,"enabled":true,"text":"x"},
              {"id":"neg","priority":-3,"enabled":true,"text":"x"}]}
            """);
        CompiledRuleset compiled = new CompiledRuleset("?", Decision.APPROVE, "NONE",
                List.of(rule("huge"), rule("big"), rule("b"), rule("a"), rule("neg"), rule("ghost")));
        CompiledRuleset rs = RulesetJson.applyJsonFields(compiled, json);
        assertEquals("V9", rs.version());
        assertEquals(Decision.HOLD, rs.defaultDecision());
        assertEquals("MULE_ACTIVITY", rs.defaultReason());
        RuleResult r = new DefaultRuleEngine().evaluate(rs, n -> java.util.Optional.empty());
        assertEquals(List.of("neg", "a", "big", "huge"), r.matchedRules(), "b is disabled, ghost is not in the ruleset");
    }
}
