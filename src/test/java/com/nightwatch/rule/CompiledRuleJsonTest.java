package com.nightwatch.rule;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.nightwatch.rule.model.CompiledRule;
import com.nightwatch.rule.model.CompiledRuleJson;
import com.nightwatch.rule.model.Decision;
import org.junit.jupiter.api.Test;

class CompiledRuleJsonTest {
    static final ObjectMapper M = new ObjectMapper();

    // Rule Language §1.7: compiled form of R-ATO-02 and R-ATO-03 (ruleset R-2).
    static final String SPEC = """
        [
         { "id": "R-ATO-02",
           "when": { "all": [
             { "fact": "f.mins_since_sim_swap", "op": "lte", "value": 60 },
             { "fact": "counterparty.is_new", "op": "eq", "value": true },
             { "any": [ { "fact": "event.amount", "op": "gte", "value": 50000 },
                        { "fact": "f.out_count_10m", "op": "gte", "value": 1 } ] } ] },
           "then": { "decision": "DECLINE", "reason": "ACCOUNT_TAKEOVER", "freeze": true },
           "stop": true },
         { "id": "R-ATO-03",
           "when": { "all": [
             { "fact": "f.failed_logins_45m", "op": "gte", "value": 2 },
             { "fact": "f.mins_since_sim_swap", "op": "lte", "value": 60 } ] },
           "then": { "decision": "HOLD", "reason": "ACCOUNT_TAKEOVER" },
           "stop": false } ]
        """;

    @Test
    void roundTripsSpecExample() throws Exception {
        JsonNode arr = M.readTree(SPEC);
        for (JsonNode rn : arr) {
            CompiledRule parsed = CompiledRuleJson.parseRule(rn, 10, true);
            JsonNode printed = CompiledRuleJson.toJson(parsed);
            // condition tree survives unchanged
            assertEquals(rn.get("when"), printed.get("when"));
            assertEquals(rn.get("stop"), printed.get("stop"));
            // re-parsing the printed form gives an equal rule
            assertEquals(parsed, CompiledRuleJson.parseRule(printed, 10, true));
        }
        CompiledRule r2 = CompiledRuleJson.parseRule(arr.get(1), 20, true);
        assertEquals(Decision.HOLD, r2.then().decision());
        assertFalse(r2.then().freeze());
        assertFalse(r2.stop());
        assertTrue(CompiledRuleJson.parseRule(arr.get(0), 10, true).then().freeze());
    }

    @Test
    void stubCompilerKeepsDefaultOnly() throws Exception {
        var rs = new StubRuleCompiler().compile(M.readTree(
                "{\"version\":\"R-1\",\"default\":{\"decision\":\"HOLD\",\"reason\":\"NONE\"},\"rules\":[]}")).get();
        assertEquals(Decision.HOLD, rs.defaultDecision());
        assertTrue(rs.rules().isEmpty());
    }
}
