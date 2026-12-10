package com.nightwatch.pipeline;

import static com.nightwatch.TestEvents.*;
import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.nightwatch.feature.SessionFactResolver;
import com.nightwatch.rule.DefaultRuleEngine;
import com.nightwatch.rule.RuleCompiler;
import com.nightwatch.rule.StubRuleCompiler;
import com.nightwatch.rule.model.CompiledRuleJson;
import com.nightwatch.rule.model.CompiledRuleset;
import com.nightwatch.rule.model.Decision;
import com.nightwatch.validate.Json;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/** Per-request 7.0 s budget: a slow rule compile never makes a request time out. No LLM involved. */
class RequestBudgetTest {
    /** First call (SESSION_START) is instant; the second (RULES_UPDATE) is a future the test completes by hand. */
    static class SlowSecondCompiler implements RuleCompiler {
        final AtomicInteger calls = new AtomicInteger();
        final CompletableFuture<CompiledRuleset> slow = new CompletableFuture<>();

        @Override
        public CompletableFuture<CompiledRuleset> compile(JsonNode rulesetJson) {
            if (calls.incrementAndGet() == 1) return new StubRuleCompiler().compile(rulesetJson);
            return slow;
        }
    }

    @Test
    void slowCompileAfterGapDoesNotTimeOutAndLateRulesApplyToLaterEvents() throws Exception {
        SlowSecondCompiler compiler = new SlowSecondCompiler();
        EventGateway gw = gateway(compiler, new DefaultRuleEngine(), SessionFactResolver.factory());
        assertEquals(Response.ack(), gw.handle(Json.write(start("S", 1500))));        // seq 1, default APPROVE
        ObjectNode upd = parse("""
            {"session_id":"S","seq":2,"type":"RULES_UPDATE","ts":"%s","received_at":"%s",
             "rules":{"version":"R-2","default":{"decision":"APPROVE","reason":"NONE"},
               "rules":[{"id":"R-NEW","priority":1,"enabled":true,"text":"anything"}]}}
            """.formatted(ts(2), ts(2)));
        assertEquals(Response.ack(), gw.handle(Json.write(upd)));                      // u = 2: ACK at once
        // seq 3 (u+1) is dropped; seq 4 (u+2) arrives immediately: gap wait (1.5 s) + compile wait, all < 7.5 s
        long t0 = System.nanoTime();
        Response r4 = gw.handle(Json.write(transfer("S", 4)));
        long ms = (System.nanoTime() - t0) / 1_000_000;
        assertEquals(200, r4.status(), r4.body());
        assertTrue(ms < 7500, "answered after " + ms + " ms");
        assertTrue(ms >= 1400, "should have waited the gap timeout, waited " + ms + " ms");
        JsonNode b4 = Json.parseObject(r4.body());
        assertEquals("APPROVE", b4.get("decision").asText(), "compile not ready: previous (default) rules");
        assertEquals("[]", b4.get("matched_rules").toString());

        // the compile finishes late: it applies to the events after it
        CompiledRuleset late = new CompiledRuleset("?", Decision.APPROVE, "NONE", List.of(CompiledRuleJson.parseRule(
                Json.parseObject("{\"id\":\"R-NEW\",\"when\":{\"fact\":\"event.amount\",\"op\":\"gte\",\"value\":1},"
                        + "\"then\":{\"decision\":\"DECLINE\",\"reason\":\"MULE_ACTIVITY\"},\"stop\":false}"), 0, true)));
        compiler.slow.complete(late);
        long t1 = System.nanoTime();
        JsonNode b5 = Json.parseObject(gw.handle(Json.write(transfer("S", 5))).body());
        assertTrue((System.nanoTime() - t1) / 1_000_000 < 500, "no waiting once the compile is done");
        assertEquals("DECLINE", b5.get("decision").asText());
        assertEquals("[\"R-NEW\"]", b5.get("matched_rules").toString());
        assertEquals("[\"MULE_ACTIVITY\"]", b5.get("reason_codes").toString());
    }

    @Test
    void failedUpdateKeepsPreviousRulesAndNeverBlocks() throws Exception {
        SlowSecondCompiler compiler = new SlowSecondCompiler();
        EventGateway gw = gateway(compiler, new DefaultRuleEngine(), SessionFactResolver.factory());
        gw.handle(Json.write(start("S", 1500)));
        ObjectNode upd = parse("""
            {"session_id":"S","seq":2,"type":"RULES_UPDATE","ts":"%s","received_at":"%s",
             "rules":{"version":"R-2","default":{"decision":"HOLD","reason":"NONE"},"rules":[]}}
            """.formatted(ts(2), ts(2)));
        gw.handle(Json.write(upd));
        compiler.slow.completeExceptionally(new IllegalStateException("all providers failed"));
        JsonNode b = Json.parseObject(gw.handle(Json.write(transfer("S", 3))).body());
        assertEquals("APPROVE", b.get("decision").asText(), "previous ruleset (default APPROVE) stays in force");
    }
}
