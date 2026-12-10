package com.nightwatch.rule.compiler;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.nightwatch.rule.model.CompiledRule;
import com.nightwatch.rule.model.CompiledRuleJson;
import com.nightwatch.rule.model.CompiledRuleset;
import com.nightwatch.rule.model.Condition;
import com.nightwatch.rule.model.Decision;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeoutException;
import org.junit.jupiter.api.Test;

/** Offline tests of the compiler plumbing with scripted LLM replies (no network). */
class LlmRuleCompilerTest {

    /** Replies are Strings (returned) or Exceptions (thrown), in order. */
    static final class FakeClient implements LlmClient {
        final Deque<Object> replies = new ArrayDeque<>();
        final List<List<Message>> calls = new ArrayList<>();
        boolean available = true;
        boolean retry = true;

        @Override
        public boolean correctiveRetry() {
            return retry;
        }

        FakeClient reply(Object... r) {
            replies.addAll(List.of(r));
            return this;
        }

        @Override
        public String name() {
            return "fake";
        }

        @Override
        public boolean available() {
            return available;
        }

        @Override
        public synchronized Reply complete(String system, List<Message> messages, Duration timeout) throws Exception {
            calls.add(List.copyOf(messages));
            Object r = replies.isEmpty() ? new IllegalStateException("no scripted reply") : replies.poll();
            if (r instanceof Exception e) throw e;
            return new Reply((String) r, 0, 0, 0, 0, 0, 1);
        }
    }

    static final String R2 = """
        {"version":"R-2","default":{"decision":"APPROVE","reason":"NONE"},"rules":[
         {"id":"R-ATO-02","priority":10,"enabled":true,"text":"Decline it as an account takeover and freeze the account when three things come together: the customer's latest SIM swap was 60 minutes ago or less, it's a transfer to a payee this customer has never paid before, and either the amount is at least 50000 Taka or this account already made at least 1 outgoing payment (a transfer, MFS cash-out, card payment or bill payment) in the 10 minutes before this one. Once that matches, don't check any further rules."},
         {"id":"R-ATO-03","priority":20,"enabled":true,"text":"If the customer has failed to log in 2 or more times in the 45 minutes before this event, and their SIM was swapped 60 minutes ago or less, hold it for the analysts as an account takeover, and keep checking the rest."}]}
        """;

    static final String R2_OUT = """
        [{"key":0,"when":{"all":[{"fact":"f.mins_since_sim_swap","op":"lte","value":60},{"fact":"counterparty.is_new","op":"eq","value":true},{"any":[{"fact":"event.amount","op":"gte","value":50000},{"fact":"f.out_count_10m","op":"gte","value":1}]}]},"then":{"decision":"DECLINE","reason":"ACCOUNT_TAKEOVER","freeze":true},"stop":true},
         {"key":1,"when":{"all":[{"fact":"f.failed_logins_45m","op":"gte","value":2},{"fact":"f.mins_since_sim_swap","op":"lte","value":60}]},"then":{"decision":"HOLD","reason":"ACCOUNT_TAKEOVER"},"stop":false}]
        """;

    static final String R2_OUT_KEY1_ONLY = """
        [{"key":1,"when":{"all":[{"fact":"f.failed_logins_45m","op":"gte","value":2},{"fact":"f.mins_since_sim_swap","op":"lte","value":60}]},"then":{"decision":"HOLD","reason":"ACCOUNT_TAKEOVER"},"stop":false}]
        """;

    private static LlmRuleCompiler compiler(LlmClient... clients) {
        return new LlmRuleCompiler(List.of(clients), new CompileCache(), Duration.ofSeconds(5), 10);
    }

    private static JsonNode json(String s) throws Exception {
        return LlmRuleCompiler.MAPPER.readTree(s);
    }

    @Test
    void compilesNight0R2InOneCallWithIdsAndPrioritiesFromJson() throws Exception {
        FakeClient fake = new FakeClient().reply("```json\n" + R2_OUT + "\n```");
        CompiledRuleset rs = compiler(fake).compile(json(R2)).get();
        assertEquals(1, fake.calls.size());
        String sent = fake.calls.get(0).get(0).text();
        assertTrue(sent.contains("\"key\":0") && sent.contains("\"key\":1") && sent.contains("45 minutes"), sent);
        assertEquals("R-2", rs.version());
        assertEquals(Decision.APPROVE, rs.defaultDecision());
        assertEquals(2, rs.rules().size());
        CompiledRule r1 = rs.rules().get(0);
        assertEquals("R-ATO-02", r1.id());
        assertEquals(10, r1.priority());
        assertTrue(r1.enabled() && r1.stop() && r1.then().freeze());
        assertEquals(Decision.DECLINE, r1.then().decision());
        CompiledRule r2 = rs.rules().get(1);
        assertEquals("R-ATO-03", r2.id());
        assertEquals(20, r2.priority());
        assertFalse(r2.stop() || r2.then().freeze());
        JsonNode expected = json(R2_OUT).get(0).get("when");
        assertEquals(expected, CompiledRuleJson.toJson(r1.when()));
    }

    @Test
    void numbersUseTheSameNodeTypeAsTheEventParser() throws Exception {
        CompiledRuleset rs = compiler(new FakeClient().reply(R2_OUT)).compile(json(R2)).get();
        Condition.All all = (Condition.All) rs.rules().get(1).when();
        Condition.Leaf leaf = (Condition.Leaf) all.children().get(0);
        assertEquals(json("{\"v\":2}").get("v"), leaf.value()); // BigIntegerNode, as events are parsed
        assertTrue(leaf.value().isBigInteger());
    }

    @Test
    void identicalTextsCompileOnceAcrossRulesets() throws Exception {
        FakeClient fake = new FakeClient().reply(R2_OUT);
        LlmRuleCompiler c = compiler(fake);
        CompiledRuleset a = c.compile(json(R2)).get();
        CompiledRuleset b = c.compile(json(R2.replace("\"R-2\"", "\"R-9\"").replace("\"priority\":10", "\"priority\":30"))).get();
        assertEquals(1, fake.calls.size());
        assertEquals(a.rules().get(0).when(), b.rules().get(0).when());
        assertEquals(30, b.rules().get(0).priority());
    }

    @Test
    void invalidOutputGetsOneCorrectiveRetry() throws Exception {
        String bad = R2_OUT.replace("\"decision\":\"HOLD\",\"reason\":\"ACCOUNT_TAKEOVER\"}",
                "\"decision\":\"HOLD\",\"reason\":\"ACCOUNT_TAKEOVER\",\"freeze\":true}");
        FakeClient fake = new FakeClient().reply(bad, R2_OUT);
        CompiledRuleset rs = compiler(fake).compile(json(R2)).get();
        assertEquals(2, fake.calls.size());
        List<LlmClient.Message> retry = fake.calls.get(1);
        assertEquals(3, retry.size());
        assertTrue(retry.get(2).text().contains("key 1: then.freeze may be true only on DECLINE"), retry.get(2).text());
        assertEquals(2, rs.rules().size());
        assertFalse(rs.rules().get(1).then().freeze());
    }

    @Test
    void clientWithoutCorrectiveRetryHandsInvalidOutputToTheNext() throws Exception {
        String bad = R2_OUT.replace("\"decision\":\"HOLD\",\"reason\":\"ACCOUNT_TAKEOVER\"}",
                "\"decision\":\"HOLD\",\"reason\":\"ACCOUNT_TAKEOVER\",\"freeze\":true}");
        FakeClient haiku = new FakeClient().reply(bad);
        haiku.retry = false;
        FakeClient sonnet = new FakeClient().reply(R2_OUT);
        CompiledRuleset rs = compiler(haiku, sonnet).compile(json(R2)).get();
        assertEquals(1, haiku.calls.size());
        assertEquals(1, sonnet.calls.size());
        String sent = sonnet.calls.get(0).get(0).text(); // only the text Haiku got wrong
        assertTrue(sent.contains("\"key\":1") && !sent.contains("\"key\":0"), sent);
        assertEquals(2, rs.rules().size());
        assertFalse(rs.rules().get(1).then().freeze());
    }

    @Test
    void strategyFlagOrdersClaudeModels() {
        CompilerConfig base = new CompilerConfig("k", null, null, "claude-sonnet-5-5", "g", "n", "medium",
                Duration.ofSeconds(5), 4, 1.8, "sonnet", "claude-haiku-5-5", false);
        List<LlmClient> sonnet = LlmRuleCompiler.providers(base);
        assertEquals(List.of("claude:claude-sonnet-5-5", "gemini:g", "nvidia:n"), sonnet.stream().map(LlmClient::name).toList());
        assertTrue(sonnet.get(0).correctiveRetry());

        CompilerConfig hf = new CompilerConfig("k", null, null, "claude-sonnet-5-5", "g", "n", "medium",
                Duration.ofSeconds(5), 4, 1.8, "haiku_first", "claude-haiku-5-5", false);
        List<LlmClient> haikuFirst = LlmRuleCompiler.providers(hf);
        assertEquals(List.of("claude:claude-haiku-5-5", "claude:claude-sonnet-5-5", "gemini:g", "nvidia:n"),
                haikuFirst.stream().map(LlmClient::name).toList());
        assertFalse(haikuFirst.get(0).correctiveRetry());
        assertTrue(haikuFirst.get(1).correctiveRetry());
    }

    @Test
    void failingProviderFallsBackToTheNext() throws Exception {
        FakeClient down = new FakeClient().reply(new TimeoutException("5 s"));
        FakeClient off = new FakeClient();
        off.available = false;
        FakeClient up = new FakeClient().reply(R2_OUT);
        CompiledRuleset rs = compiler(down, off, up).compile(json(R2)).get();
        assertEquals(2, rs.rules().size());
        assertEquals(1, down.calls.size());
        assertEquals(0, off.calls.size());
        assertEquals(1, up.calls.size());
    }

    @Test
    void nextProviderGetsOnlyTheTextsStillMissing() throws Exception {
        FakeClient partial = new FakeClient().reply(R2_OUT_KEY1_ONLY, R2_OUT_KEY1_ONLY);
        FakeClient second = new FakeClient().reply(R2_OUT);
        CompiledRuleset rs = compiler(partial, second).compile(json(R2)).get();
        assertEquals(2, rs.rules().size());
        String sent = second.calls.get(0).get(0).text();
        assertTrue(sent.contains("\"key\":0") && !sent.contains("\"key\":1"), sent);
    }

    @Test
    void ruleNoProviderCompiledIsDroppedAndRetriedLater() throws Exception {
        FakeClient fake = new FakeClient().reply(R2_OUT_KEY1_ONLY, R2_OUT_KEY1_ONLY);
        LlmRuleCompiler c = compiler(fake);
        CompiledRuleset rs = c.compile(json(R2)).get();
        assertEquals(List.of("R-ATO-03"), rs.rules().stream().map(CompiledRule::id).toList());
        fake.reply(R2_OUT); // the failed text was not cached: a later ruleset asks again
        CompiledRuleset again = c.compile(json(R2)).get();
        assertEquals(2, again.rules().size());
        assertEquals(3, fake.calls.size());
        assertFalse(fake.calls.get(2).get(0).text().contains("\"key\":1"));
    }

    @Test
    void nothingCompiledFailsTheFuture() {
        FakeClient off = new FakeClient();
        off.available = false;
        ExecutionException e = assertThrows(ExecutionException.class, () -> compiler(off).compile(json(R2)).get());
        assertTrue(e.getCause().getMessage().contains("no rule of ruleset R-2"), e.toString());
    }

    @Test
    void disabledRulesAreNotSentAndLeftOut() throws Exception {
        FakeClient fake = new FakeClient().reply(R2_OUT_KEY1_ONLY.replace("\"key\":1", "\"key\":0"));
        CompiledRuleset rs = compiler(fake).compile(json(R2.replace("\"priority\":10,\"enabled\":true", "\"priority\":10,\"enabled\":false"))).get();
        assertEquals(List.of("R-ATO-03"), rs.rules().stream().map(CompiledRule::id).toList());
        assertFalse(fake.calls.get(0).get(0).text().contains("SIM swap was"));
    }

    @Test
    void emptyRulesetNeedsNoCall() throws Exception {
        FakeClient fake = new FakeClient();
        CompiledRuleset rs = compiler(fake).compile(json("{\"version\":\"R-0\",\"default\":{\"decision\":\"HOLD\",\"reason\":\"NONE\"},\"rules\":[]}")).get();
        assertTrue(rs.rules().isEmpty());
        assertEquals(Decision.HOLD, rs.defaultDecision());
        assertEquals(0, fake.calls.size());
    }

    @Test
    void largeRulesetsAreSplitIntoParallelCalls() throws Exception {
        FakeClient fake = new FakeClient().reply(R2_OUT_KEY1_ONLY.replace("\"key\":1", "\"key\":0"),
                R2_OUT_KEY1_ONLY.replace("\"key\":1", "\"key\":0"));
        LlmRuleCompiler c = new LlmRuleCompiler(List.of(fake), new CompileCache(), Duration.ofSeconds(5), 1);
        CompiledRuleset rs = c.compile(json(R2)).get();
        assertEquals(2, fake.calls.size());
        assertEquals(2, rs.rules().size());
    }

    @Test
    void extractsArraysFromWrappedAnswers() throws Exception {
        assertEquals(2, LlmRuleCompiler.extractArray("Here:\n```json\n" + R2_OUT + "```").size());
        assertEquals(2, LlmRuleCompiler.extractArray("{\"rules\":" + R2_OUT + "}").size());
        assertEquals(1, LlmRuleCompiler.extractArray(json(R2_OUT).get(0).toString()).size());
    }

    @Test
    void isMissingValueIsStoredAsNull() throws Exception {
        var ct = LlmRuleCompiler.toCompiled(json(
                "{\"key\":0,\"when\":{\"fact\":\"event.memo\",\"op\":\"is_missing\",\"value\":true},\"then\":{\"decision\":\"HOLD\",\"reason\":\"NONE\"},\"stop\":false}"));
        assertTrue(((Condition.Leaf) ct.when()).value().isNull());
        assertFalse(ct.then().freeze());
    }
}
