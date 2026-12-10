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
import java.util.concurrent.TimeoutException;

/** Spec §10: the decision pipeline for one valid event, called in seq order under the session lock. */
public class DecisionPipeline implements EventProcessor {
    /** A request waits for a pending compile at most this long (and never beyond its own 7.0 s budget). */
    public static final long COMPILE_WAIT_MS = 6500;

    private final RuleCompiler compiler;
    private final RuleEngine engine;
    private final FactResolverFactory facts;

    public DecisionPipeline(RuleCompiler compiler, RuleEngine engine, FactResolverFactory facts) {
        this.compiler = compiler;
        this.engine = engine;
        this.facts = facts;
    }

    @Override
    public Response process(Session s, ObjectNode e, String type, long deadlineNanos) {
        try {
            return decide(s, e, type, deadlineNanos);
        } finally {
            // features of later events see this one, whatever it was decided (current event never sees itself)
            s.history.add(HistoryEvent.of(e));
        }
    }

    private Response decide(Session s, ObjectNode e, String type, long deadlineNanos) {
        switch (type) {
            case "SESSION_START" -> startCompile(s, e.get("config").get("rules"), true);
            case "RULES_UPDATE" -> startCompile(s, e.get("rules"), false);
            case "ANALYST_VERDICT" -> verdict(s, e);
            default -> {
                if (EventValidator.isMoney(type)) return money(s, e, type, deadlineNanos);
            }
        }
        return Response.ack();
    }

    // ---- rulesets: ACK now, compile in the background; never fails, never blocks past the request budget ----

    /**
     * SESSION_START: the ruleset's default is live at once (default only until the compile finishes).
     * RULES_UPDATE: the previous rules stay live until the new compile finishes. A compile that fails changes
     * nothing; one that finishes late still replaces the live rules for the events after it.
     */
    private void startCompile(Session s, JsonNode rulesJson, boolean first) {
        long gen = ++s.compileGen;
        if (first) s.liveRules = StubRuleCompiler.defaultOnly(rulesJson);
        CompletableFuture<CompiledRuleset> f;
        try {
            f = compiler.compile(rulesJson).thenApply(rs -> RulesetJson.applyJsonFields(rs, rulesJson));
        } catch (Throwable t) {
            f = CompletableFuture.failedFuture(t);
        }
        s.compiling = f.handle((rs, ex) -> {
            if (ex == null && rs != null) {
                synchronized (s.rulesLock) {
                    if (gen > s.appliedGen) { // an older compile finishing after a newer one is ignored
                        s.appliedGen = gen;
                        s.liveRules = rs;
                    }
                }
            }
            return (Void) null;
        });
    }

    /**
     * The rules for this event. If a compile is still running, wait for it at most
     * min(6.5 s, time left of this request's 7.0 s budget); then use the best ruleset available.
     * Once a request has waited out a compile, later requests do not wait for that same compile again.
     */
    private CompiledRuleset liveRuleset(Session s, long deadlineNanos) {
        CompletableFuture<Void> c = s.compiling;
        if (c != null && !c.isDone() && s.compileGen > s.gaveUpGen) {
            long gen = s.compileGen;
            long waitMs = Math.min(COMPILE_WAIT_MS, TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime()));
            if (waitMs > 0) {
                try {
                    c.get(waitMs, TimeUnit.MILLISECONDS);
                } catch (TimeoutException ex) {
                    s.gaveUpGen = gen;
                } catch (Exception ignored) {
                    // interrupted: fall through with what we have
                }
            }
        }
        return s.liveRules;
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

    private Response money(Session s, ObjectNode e, String type, long deadlineNanos) {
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
        RuleResult r = evaluate(s, e, type, deadlineNanos);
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

    private RuleResult evaluate(Session s, ObjectNode e, String type, long deadlineNanos) {
        CompiledRuleset rs = liveRuleset(s, deadlineNanos);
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
