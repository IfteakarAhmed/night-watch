package com.nightwatch.pipeline;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.nightwatch.feature.FactResolverFactory;
import com.nightwatch.feature.HistoryEvent;
import com.nightwatch.ledger.Ledger;
import com.nightwatch.rule.RuleCompiler;
import com.nightwatch.rule.RuleEngine;
import com.nightwatch.rule.RuleResult;
import com.nightwatch.rule.RulesetJson;
import com.nightwatch.rule.StubRuleCompiler;
import com.nightwatch.rule.model.CompiledRuleset;
import com.nightwatch.rule.model.Decision;
import com.nightwatch.session.Session;
import com.nightwatch.validate.EventValidator;
import com.nightwatch.validate.Json;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/** Spec §10: the decision pipeline for one valid event, called in seq order under the session lock. */
public class DecisionPipeline implements EventProcessor {
    static final long COMPILE_TIMEOUT_MS = 6500; // the compiler's whole-ruleset deadline; HTTP limit is 8 s

    private final RuleCompiler compiler;
    private final RuleEngine engine;
    private final FactResolverFactory facts;

    public DecisionPipeline(RuleCompiler compiler, RuleEngine engine, FactResolverFactory facts) {
        this.compiler = compiler;
        this.engine = engine;
        this.facts = facts;
    }

    @Override
    public Response process(Session s, ObjectNode e, String type) {
        try {
            return decide(s, e, type);
        } finally {
            // features of later events see this one, whatever it was decided (current event never sees itself)
            s.history.add(HistoryEvent.of(e));
        }
    }

    private Response decide(Session s, ObjectNode e, String type) {
        switch (type) {
            case "SESSION_START" -> startCompile(s, e.get("config").get("rules"), null);
            case "RULES_UPDATE" -> startCompile(s, e.get("rules"), s.ruleset);
            case "ANALYST_VERDICT" -> verdict(s, e);
            default -> {
                if (EventValidator.isMoney(type)) return money(s, e, type);
            }
        }
        return Response.ack();
    }

    // ---- rulesets: ACK now, compile in the background; never fails ----

    private void startCompile(Session s, JsonNode rulesJson, CompletableFuture<CompiledRuleset> previous) {
        CompletableFuture<CompiledRuleset> f;
        try {
            f = compiler.compile(rulesJson).thenApply(rs -> RulesetJson.applyJsonFields(rs, rulesJson));
        } catch (Throwable t) {
            f = CompletableFuture.failedFuture(t);
        }
        // On failure: RULES_UPDATE keeps the previous ruleset, SESSION_START uses the default only.
        s.ruleset = f.orTimeout(COMPILE_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                .exceptionally(ex -> previous != null ? previous.join() : StubRuleCompiler.defaultOnly(rulesJson));
    }

    private CompiledRuleset liveRuleset(Session s) {
        try {
            return s.ruleset.get(COMPILE_TIMEOUT_MS + 500, TimeUnit.MILLISECONDS);
        } catch (Exception ex) {
            return CompiledRuleset.defaultOnly("", Decision.APPROVE, "NONE");
        }
    }

    // ---- §10.4 analyst verdicts ----

    private void verdict(Session s, ObjectNode e) {
        JsonNode ref = e.get("ref_seq");
        if (!ref.canConvertToLong()) return;
        long refSeq = ref.asLong();
        boolean fraud = e.get("verdict").asText().equals("FRAUD");
        s.ledger.resolveHold(refSeq, fraud);
        Session.Stored stored = s.done.get(refSeq);
        if (fraud && stored != null && stored.payload().path("type").asText().equals("TRANSFER")) {
            s.ledger.confirmFraudPayee(stored.payload().get("counterparty").get("account_id").asText());
        }
    }

    // ---- §10.2 money events ----

    private Response money(Session s, ObjectNode e, String type) {
        Ledger ledger = s.ledger;
        String acct = e.get("account_id").asText();
        long amount = e.get("amount").asLong();

        // 1. money in: always credited, even into a frozen account
        if (EventValidator.MONEY_IN.contains(type)) {
            ledger.credit(acct, amount);
            return respond(Decision.APPROVE, List.of("NONE"), List.of(), null, ledger.available(acct), null,
                    "Money in: credited " + amount + " to " + acct + ".");
        }
        // 2. frozen
        if (ledger.isFrozen(acct)) {
            return respond(Decision.DECLINE, List.of("ACCOUNT_FROZEN"), List.of(), null, ledger.available(acct), null,
                    "Declined: account " + acct + " is frozen.");
        }
        // 3. funds
        long before = ledger.available(acct);
        if (before < amount) {
            return respond(Decision.DECLINE, List.of("INSUFFICIENT_FUNDS"), List.of(), null, before, null,
                    "Declined: available balance " + before + " is lower than the amount " + amount + ".");
        }
        // 4. rules
        RuleResult r = evaluate(s, e, type);
        Decision decision = r.decision();
        List<String> reasons = r.reasonCodes();
        String hour = Ledger.hourBucket(e.get("ts").asText());
        // 5. hold capacity
        boolean capacityExceeded = false;
        if (decision == Decision.HOLD && !ledger.holdCapacityLeft(hour)) {
            decision = Decision.APPROVE;
            reasons = List.of("HOLD_CAPACITY_EXCEEDED");
            capacityExceeded = true;
        }
        // 6. freeze
        boolean freeze = decision == Decision.DECLINE && r.freeze();
        if (freeze) ledger.freeze(acct);
        // 7. apply
        String receiver = internalReceiver(e, type);
        switch (decision) {
            case APPROVE -> {
                ledger.debit(acct, amount);
                if (receiver != null) ledger.credit(receiver, amount);
            }
            case HOLD -> ledger.hold(new Ledger.Hold(e.get("seq").asLong(), acct, amount, receiver), hour);
            case DECLINE -> { }
        }
        return respond(decision, reasons, r.matchedRules(), freeze ? acct : null, ledger.available(acct),
                r.factsMap(), explain(decision, reasons, r, capacityExceeded, freeze));
    }

    private RuleResult evaluate(Session s, ObjectNode e, String type) {
        CompiledRuleset rs = liveRuleset(s);
        try {
            return engine.evaluate(rs, facts.create(s, e, type));
        } catch (Throwable t) {
            return new RuleResult(rs.defaultDecision(), List.of(rs.defaultReason()), List.of(), false, Map.of());
        }
    }

    private static String internalReceiver(ObjectNode e, String type) {
        if (!type.equals("TRANSFER") || !e.get("rail").asText().equals("INTERNAL")) return null;
        return e.get("counterparty").get("account_id").asText();
    }

    private static String explain(Decision d, List<String> reasons, RuleResult r, boolean capacity, boolean freeze) {
        StringBuilder sb = new StringBuilder();
        if (r.matchedRules().isEmpty()) {
            sb.append(d).append(": no rule matched, ruleset default (").append(String.join(", ", reasons)).append(").");
        } else {
            sb.append(capacity ? "HOLD" : d.toString()).append(" by ").append(String.join(", ", r.matchedRules()))
                    .append(" (").append(String.join(", ", r.reasonCodes())).append(").");
        }
        if (capacity) sb.append(" Hold capacity for this hour is used up, so approved.");
        if (freeze) sb.append(" Account frozen.");
        if (!r.factsMap().isEmpty()) {
            sb.append(" Facts: ");
            r.factsMap().forEach((k, v) -> sb.append(k).append('=').append(v == null ? "null" : v.toString()).append(", "));
            sb.setLength(sb.length() - 2);
            sb.append('.');
        }
        return sb.toString();
    }

    private static Response respond(Decision decision, List<String> reasons, List<String> matched, String freezeAccount,
                                    long balanceAfter, Map<String, JsonNode> factsMap, String explanation) {
        ObjectNode o = Json.MAPPER.createObjectNode();
        o.put("decision", decision.name());
        ArrayNode rc = o.putArray("reason_codes");
        reasons.forEach(rc::add);
        ArrayNode mr = o.putArray("matched_rules");
        matched.forEach(mr::add);
        ArrayNode actions = o.putArray("actions");
        if (freezeAccount != null) actions.addObject().put("type", "FREEZE").put("account_id", freezeAccount);
        o.put("balance_after", balanceAfter);
        ObjectNode f = o.putObject("facts");
        if (factsMap != null) factsMap.forEach((k, v) -> f.set(k, v == null ? f.nullNode() : v));
        o.put("explanation", explanation);
        return new Response(200, Json.write(o));
    }
}
