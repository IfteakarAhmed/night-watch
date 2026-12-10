package com.nightwatch.rule;

import static org.junit.jupiter.api.Assertions.*;

import com.nightwatch.rule.model.CompiledRule;
import com.nightwatch.rule.model.CompiledRuleJson;
import com.nightwatch.rule.model.CompiledRuleset;
import com.nightwatch.rule.model.Decision;
import com.nightwatch.validate.Json;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class DefaultRuleEngineTest {
    final DefaultRuleEngine engine = new DefaultRuleEngine();

    static CompiledRule rule(String id, int prio, boolean enabled, String when, String decision, String reason,
                             boolean freeze, boolean stop) {
        String json = "{\"id\":\"" + id + "\",\"when\":" + when + ",\"then\":{\"decision\":\"" + decision
                + "\",\"reason\":\"" + reason + "\",\"freeze\":" + freeze + "},\"stop\":" + stop + "}";
        return CompiledRuleJson.parseRule(Json.parseObject(json), prio, enabled);
    }

    static CompiledRuleset rs(CompiledRule... rules) {
        return new CompiledRuleset("V", Decision.APPROVE, "NONE", List.of(rules));
    }

    static final String TRUE = "{\"all\":[]}";
    static final String FALSE = "{\"any\":[]}";

    static String leaf(String fact, String op, String value) {
        return "{\"fact\":\"" + fact + "\",\"op\":\"" + op + "\",\"value\":" + value + "}";
    }

    @Test
    void orderByPriorityThenIdCodePoints() {
        RuleResult r = engine.evaluate(rs(
                rule("b", 5, true, TRUE, "HOLD", "MULE_ACTIVITY", false, false),
                rule("a", 5, true, TRUE, "HOLD", "CARD_TESTING", false, false),
                rule("Z", 5, true, TRUE, "HOLD", "CARD_TESTING", false, false),
                rule("first", 1, true, TRUE, "APPROVE", "NONE", false, false)),
                EvaluatorTest.facts("{}"));
        assertEquals(List.of("first", "Z", "a", "b"), r.matchedRules());
        assertEquals(Decision.HOLD, r.decision());
        assertEquals(List.of("CARD_TESTING", "MULE_ACTIVITY"), r.reasonCodes());
    }

    @Test
    void codePointOrderNotUtf16() {
        // U+1F600 (surrogate pair) must sort after U+FF5E in code-point order, before it in UTF-16 order
        assertTrue(DefaultRuleEngine.compareCodePoints("😀", "～") > 0);
        assertTrue(DefaultRuleEngine.compareCodePoints("R-1", "R-10") < 0);
    }

    @Test
    void stopEndsEvaluationButFactsCoverAllEnabledRules() {
        RuleResult r = engine.evaluate(rs(
                rule("R1", 1, true, leaf("f.out_count_10m", "gte", "0"), "DECLINE", "ACCOUNT_TAKEOVER", true, true),
                rule("R2", 2, true, leaf("counterparty.is_new", "eq", "true"), "HOLD", "MULE_ACTIVITY", false, false),
                rule("R3", 3, false, leaf("f.tr_max_60m", "gt", "0"), "HOLD", "MULE_ACTIVITY", false, false),
                rule("R4", 4, true, "{\"all\":[" + leaf("event.amount", "gt", "1") + "," + leaf("f.failed_logins_15m", "gt", "1")
                        + "," + leaf("txn.hour", "is_missing", "null") + "]}", "HOLD", "NONE", false, false)),
                EvaluatorTest.facts("{\"f.out_count_10m\":0,\"event.amount\":5}"));
        assertEquals(List.of("R1"), r.matchedRules());
        assertEquals(Decision.DECLINE, r.decision());
        assertTrue(r.freeze());
        assertEquals(List.of("f.out_count_10m", "counterparty.is_new", "txn.hour"), new ArrayList<>(r.factsMap().keySet()),
                "after-stop rules included; disabled, event.* and undefined names excluded");
        assertNull(r.factsMap().get("counterparty.is_new"));
    }

    @Test
    void noMatchGivesDefaultAndStillReportsFacts() {
        CompiledRuleset set = new CompiledRuleset("V", Decision.HOLD, "DORMANT_REACTIVATION",
                List.of(rule("R", 1, true, leaf("account.balance", "lt", "0"), "DECLINE", "NONE", false, true)));
        RuleResult r = engine.evaluate(set, EvaluatorTest.facts("{\"account.balance\":10}"));
        assertEquals(Decision.HOLD, r.decision());
        assertEquals(List.of("DORMANT_REACTIVATION"), r.reasonCodes());
        assertEquals(List.of(), r.matchedRules());
        assertEquals(10, r.factsMap().get("account.balance").asInt());
    }

    // ---- combine(): organizers confirmed strictest decision wins; reasons only from rules with that decision ----

    static RuleResult run(CompiledRule... rules) {
        return new DefaultRuleEngine().evaluate(rs(rules), EvaluatorTest.facts("{}"));
    }

    @Test
    void twoWinningRulesWithDifferentReasonsBothListedInEvaluationOrder() {
        RuleResult r = run(
                rule("R-20", 20, true, TRUE, "HOLD", "MULE_ACTIVITY", false, false),
                rule("R-10", 10, true, TRUE, "HOLD", "SOCIAL_ENGINEERING_SCAM", false, false));
        assertEquals(Decision.HOLD, r.decision());
        assertEquals(List.of("SOCIAL_ENGINEERING_SCAM", "MULE_ACTIVITY"), r.reasonCodes());
        assertEquals(List.of("R-10", "R-20"), r.matchedRules());
    }

    @Test
    void loserRuleReasonIsNotListed() {
        RuleResult r = run(
                rule("A", 1, true, TRUE, "HOLD", "MULE_ACTIVITY", false, false),
                rule("B", 2, true, TRUE, "DECLINE", "CARD_TESTING", false, false));
        assertEquals(Decision.DECLINE, r.decision());
        assertEquals(List.of("CARD_TESTING"), r.reasonCodes());
        assertEquals(List.of("A", "B"), r.matchedRules(), "losers still appear in matched_rules");
    }

    @Test
    void declineBeatsEarlierHoldAndLaterApprove() {
        RuleResult r = run(
                rule("1-hold", 1, true, TRUE, "HOLD", "ACCOUNT_TAKEOVER", false, false),
                rule("2-decline", 2, true, TRUE, "DECLINE", "DORMANT_REACTIVATION", true, false),
                rule("3-approve", 3, true, TRUE, "APPROVE", "NONE", false, false));
        assertEquals(Decision.DECLINE, r.decision());
        assertEquals(List.of("DORMANT_REACTIVATION"), r.reasonCodes());
        assertEquals(List.of("1-hold", "2-decline", "3-approve"), r.matchedRules());
        assertTrue(r.freeze());
    }

    @Test
    void matchedNoneRuleWithWinningDecisionIsListedAfterRealReasonInEvaluationOrder() {
        RuleResult r = run(
                rule("A", 1, true, TRUE, "DECLINE", "ACCOUNT_TAKEOVER", false, false),
                rule("B", 2, true, TRUE, "DECLINE", "NONE", false, false));
        assertEquals(List.of("ACCOUNT_TAKEOVER", "NONE"), r.reasonCodes());
        RuleResult first = run(
                rule("A", 1, true, TRUE, "DECLINE", "NONE", false, false),
                rule("B", 2, true, TRUE, "DECLINE", "ACCOUNT_TAKEOVER", false, false));
        assertEquals(List.of("NONE", "ACCOUNT_TAKEOVER"), first.reasonCodes());
    }

    @Test
    void matchedNoneRuleWithLosingDecisionIsNotListed() {
        RuleResult r = run(
                rule("A", 1, true, TRUE, "HOLD", "NONE", false, false),
                rule("B", 2, true, TRUE, "DECLINE", "MULE_ACTIVITY", false, false));
        assertEquals(List.of("MULE_ACTIVITY"), r.reasonCodes());
    }

    @Test
    void duplicateWinningReasonsListedOnce() {
        RuleResult r = run(
                rule("A", 1, true, TRUE, "HOLD", "MULE_ACTIVITY", false, false),
                rule("B", 2, true, TRUE, "HOLD", "CARD_TESTING", false, false),
                rule("C", 3, true, TRUE, "HOLD", "MULE_ACTIVITY", false, false));
        assertEquals(List.of("MULE_ACTIVITY", "CARD_TESTING"), r.reasonCodes());
    }

    @Test
    void combineMostSevereAndFreezeOnlyFromDecline() {
        RuleResult r = engine.evaluate(rs(
                rule("A", 1, true, TRUE, "HOLD", "MULE_ACTIVITY", false, false),
                rule("B", 2, true, TRUE, "DECLINE", "CARD_TESTING", false, false),
                rule("C", 3, true, TRUE, "DECLINE", "CARD_TESTING", false, false),
                rule("D", 4, true, FALSE, "DECLINE", "NONE", true, false)),
                EvaluatorTest.facts("{}"));
        assertEquals(Decision.DECLINE, r.decision());
        assertEquals(List.of("CARD_TESTING"), r.reasonCodes());
        assertEquals(List.of("A", "B", "C"), r.matchedRules());
        assertFalse(r.freeze());
    }
}
