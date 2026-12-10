package com.nightwatch.rule.compiler;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.List;
import org.junit.jupiter.api.Test;

class CompiledRuleValidatorTest {

    private static List<String> check(String json) throws Exception {
        return CompiledRuleValidator.validate(LlmRuleCompiler.MAPPER.readTree(json));
    }

    private static String rule(String when, String then, String stop) {
        return "{\"key\":0,\"when\":" + when + ",\"then\":" + then + ",\"stop\":" + stop + "}";
    }

    private static final String HOLD = "{\"decision\":\"HOLD\",\"reason\":\"ACCOUNT_TAKEOVER\"}";

    @Test
    void allExpectedCaseOutputsAreValid() throws Exception {
        for (CompilerCases.Case c : CompilerCases.load()) {
            assertEquals(List.of(), CompiledRuleValidator.validate(c.expected()), c.name());
        }
    }

    @Test
    void rejectsFreezeOnHold() throws Exception {
        List<String> e = check(rule("{\"all\":[]}", "{\"decision\":\"HOLD\",\"reason\":\"NONE\",\"freeze\":true}", "false"));
        assertTrue(e.toString().contains("only on DECLINE"), e.toString());
    }

    @Test
    void rejectsBadEnumsOpsAndStop() throws Exception {
        assertFalse(check(rule("{\"all\":[]}", "{\"decision\":\"BLOCK\",\"reason\":\"NONE\"}", "false")).isEmpty());
        assertFalse(check(rule("{\"all\":[]}", "{\"decision\":\"HOLD\",\"reason\":\"FRAUD\"}", "false")).isEmpty());
        assertFalse(check(rule("{\"fact\":\"event.amount\",\"op\":\"ge\",\"value\":1}", HOLD, "false")).isEmpty());
        assertFalse(check(rule("{\"all\":[]}", HOLD, "\"true\"")).isEmpty());
        assertFalse(check("{\"key\":0,\"when\":{\"all\":[]},\"then\":" + HOLD + "}").isEmpty());
    }

    @Test
    void valueTypesPerOperator() throws Exception {
        assertFalse(check(rule("{\"fact\":\"event.amount\",\"op\":\"gte\",\"value\":\"5\"}", HOLD, "false")).isEmpty());
        assertFalse(check(rule("{\"fact\":\"event.amount\",\"op\":\"gte\",\"value\":5.0}", HOLD, "false")).isEmpty());
        assertFalse(check(rule("{\"fact\":\"event.amount\",\"op\":\"gte\",\"value\":true}", HOLD, "false")).isEmpty());
        assertFalse(check(rule("{\"fact\":\"event.memo\",\"op\":\"contains_any\",\"value\":[1]}", HOLD, "false")).isEmpty());
        assertFalse(check(rule("{\"fact\":\"event.rail\",\"op\":\"in\",\"value\":\"RTGS\"}", HOLD, "false")).isEmpty());
        assertFalse(check(rule("{\"fact\":\"event.rail\",\"op\":\"eq\",\"value\":[\"RTGS\"]}", HOLD, "false")).isEmpty());
        assertTrue(check(rule("{\"fact\":\"event.amount\",\"op\":\"gt\",\"value\":-5}", HOLD, "false")).isEmpty());
        assertTrue(check(rule("{\"fact\":\"event.amount\",\"op\":\"gt\",\"value\":99999999999999999999}", HOLD, "false")).isEmpty());
        assertTrue(check(rule("{\"fact\":\"counterparty.is_new\",\"op\":\"eq\",\"value\":1}", HOLD, "false")).isEmpty());
        assertTrue(check(rule("{\"fact\":\"event.memo\",\"op\":\"is_missing\"}", HOLD, "false")).isEmpty());
        assertTrue(check(rule("{\"fact\":\"f.risk_score\",\"op\":\"gt\",\"value\":0}", HOLD, "false")).isEmpty());
    }

    @Test
    void conditionShapeAndDepth() throws Exception {
        assertFalse(check(rule("{\"all\":[],\"fact\":\"event.amount\",\"op\":\"gt\",\"value\":1}", HOLD, "false")).isEmpty());
        assertFalse(check(rule("{\"all\":{}}", HOLD, "false")).isEmpty());
        assertFalse(check(rule("{\"fact\":\"amount\",\"op\":\"gt\",\"value\":1}", HOLD, "false")).isEmpty());
        String leaf = "{\"fact\":\"event.amount\",\"op\":\"gt\",\"value\":1}";
        String five = leaf;
        for (int i = 0; i < 5; i++) five = "{\"not\":" + five + "}";
        assertTrue(check(rule(five, HOLD, "false")).isEmpty());
        JsonNode deep = LlmRuleCompiler.MAPPER.readTree(rule("{\"not\":" + five + "}", HOLD, "false"));
        assertFalse(CompiledRuleValidator.validate(deep).isEmpty());
    }
}
