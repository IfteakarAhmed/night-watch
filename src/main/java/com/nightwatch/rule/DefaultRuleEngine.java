package com.nightwatch.rule;

import com.fasterxml.jackson.databind.JsonNode;
import com.nightwatch.feature.FactNames;
import com.nightwatch.feature.FactResolver;
import com.nightwatch.rule.model.CompiledRule;
import com.nightwatch.rule.model.CompiledRuleset;
import com.nightwatch.rule.model.Condition;
import com.nightwatch.rule.model.Decision;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Rule Language §1.2: enabled rules by priority, then id (code points); stop; default; facts of every enabled rule. */
public class DefaultRuleEngine implements RuleEngine {

    static final Comparator<CompiledRule> ORDER = Comparator.comparingInt(CompiledRule::priority)
            .thenComparing(CompiledRule::id, DefaultRuleEngine::compareCodePoints);

    @Override
    public RuleResult evaluate(CompiledRuleset rs, FactResolver facts) {
        List<CompiledRule> rules = rs.rules().stream().filter(CompiledRule::enabled).sorted(ORDER).toList();
        List<CompiledRule> matched = new ArrayList<>();
        for (CompiledRule r : rules) {
            if (Evaluator.eval(r.when(), facts)) {
                matched.add(r);
                if (r.stop()) break;
            }
        }
        RuleResult result = combine(rs, matched);
        return new RuleResult(result.decision(), result.reasonCodes(), result.matchedRules(), result.freeze(),
                factsMap(rules, facts));
    }

    /**
     * ASSUMPTION (not stated in the spec): with several matches the final decision is the most severe
     * (DECLINE > HOLD > APPROVE); reason_codes are the reasons of the matched rules with that decision,
     * in evaluation order, without duplicates. freeze = any matched DECLINE rule says freeze.
     */
    static RuleResult combine(CompiledRuleset rs, List<CompiledRule> matched) {
        if (matched.isEmpty()) {
            return new RuleResult(rs.defaultDecision(), List.of(rs.defaultReason()), List.of(), false, Map.of());
        }
        Decision decision = Decision.APPROVE;
        for (CompiledRule r : matched) {
            if (r.then().decision().ordinal() > decision.ordinal()) decision = r.then().decision();
        }
        Set<String> reasons = new LinkedHashSet<>();
        boolean freeze = false;
        List<String> ids = new ArrayList<>();
        for (CompiledRule r : matched) {
            ids.add(r.id());
            if (r.then().decision() == decision) reasons.add(r.then().reason());
            if (r.then().decision() == Decision.DECLINE && r.then().freeze()) freeze = true;
        }
        return new RuleResult(decision, List.copyOf(reasons), ids, freeze, Map.of());
    }

    /** Every built-in/feature read by any enabled rule (even ones not reached); null when missing. */
    static Map<String, JsonNode> factsMap(List<CompiledRule> enabledRules, FactResolver facts) {
        Set<String> names = new LinkedHashSet<>();
        for (CompiledRule r : enabledRules) collect(r.when(), names);
        Map<String, JsonNode> out = new LinkedHashMap<>();
        for (String n : names) {
            JsonNode v;
            try {
                v = facts.get(n).filter(x -> !x.isNull()).orElse(null);
            } catch (RuntimeException ex) {
                v = null;
            }
            out.put(n, v);
        }
        return out;
    }

    private static void collect(Condition c, Set<String> names) {
        switch (c) {
            case Condition.Leaf l -> { if (FactNames.isReported(l.fact())) names.add(l.fact()); }
            case Condition.All a -> a.children().forEach(ch -> collect(ch, names));
            case Condition.Any a -> a.children().forEach(ch -> collect(ch, names));
            case Condition.Not n -> collect(n.child(), names);
        }
    }

    public static int compareCodePoints(String a, String b) {
        int i = 0, j = 0;
        while (i < a.length() && j < b.length()) {
            int ca = a.codePointAt(i), cb = b.codePointAt(j);
            if (ca != cb) return Integer.compare(ca, cb);
            i += Character.charCount(ca);
            j += Character.charCount(cb);
        }
        return Integer.compare(a.length() - i, b.length() - j);
    }
}
