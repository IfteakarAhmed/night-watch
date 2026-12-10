package com.nightwatch.pipeline;

import static com.nightwatch.TestEvents.*;
import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.BooleanNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.nightwatch.feature.EventFacts;
import com.nightwatch.feature.FactResolverFactory;
import com.nightwatch.rule.RuleEngine;
import com.nightwatch.rule.RuleResult;
import com.nightwatch.rule.model.Decision;
import com.nightwatch.validate.Json;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Random;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class DecisionPipelineTest {
    /** Facts: event.* plus counterparty.confirmed_fraud from the ledger. */
    static final FactResolverFactory FACTS = (session, event, type) -> name -> {
        if (name.equals("counterparty.confirmed_fraud")) {
            return Optional.of(BooleanNode.valueOf(
                    session.ledger.isConfirmedFraud(event.get("counterparty").get("account_id").asText())));
        }
        return EventFacts.get(event, name);
    };

    /** Test engine driven by the memo: "HOLD", "DECLINE", "FREEZE"; anything else -> default. */
    static final RuleEngine ENGINE = (rs, facts) -> {
        Map<String, JsonNode> fm = new LinkedHashMap<>();
        fm.put("counterparty.confirmed_fraud", facts.get("counterparty.confirmed_fraud").orElse(null));
        String memo = facts.get("event.memo").map(JsonNode::asText).orElse("");
        return switch (memo) {
            case "HOLD" -> new RuleResult(Decision.HOLD, List.of("ACCOUNT_TAKEOVER"), List.of("R-H"), false, fm);
            case "DECLINE" -> new RuleResult(Decision.DECLINE, List.of("MULE_ACTIVITY"), List.of("R-D"), false, fm);
            case "FREEZE" -> new RuleResult(Decision.DECLINE, List.of("ACCOUNT_TAKEOVER"), List.of("R-F"), true, fm);
            default -> new RuleResult(rs.defaultDecision(), List.of(rs.defaultReason()), List.of(), false, fm);
        };
    };

    EventGateway gw;
    long seq;

    @BeforeEach
    void setUp() {
        gw = gateway(ENGINE, FACTS);
        assertEquals(Response.ack(), gw.handle(Json.write(start("S", 1500))));
        seq = 2;
    }

    JsonNode send(ObjectNode e) {
        Response r = gw.handle(Json.write(e));
        assertEquals(200, r.status(), r.body());
        return Json.parseObject(r.body());
    }

    ObjectNode tr(String account, long amount, String memo) {
        ObjectNode t = transfer("S", seq++);
        t.put("account_id", account).put("amount", amount).put("memo", memo);
        return t;
    }

    ObjectNode internal(long amount, String memo) {
        ObjectNode t = tr("A-1", amount, memo);
        t.put("rail", "INTERNAL");
        ((ObjectNode) t.get("counterparty")).put("account_id", "A-2");
        return t;
    }

    ObjectNode salary(String account, long amount) {
        return parse("""
            {"session_id":"S","seq":%d,"type":"SALARY_CREDIT","ts":"%s","received_at":"%s",
             "customer":{"id":"C-1","segment":"SALARIED","age_band":"26-35","avg_monthly_out":30000,
               "home_geo":"Rajshahi","account_age_days":1460,"last_active_days":1},
             "account_id":"%s","amount":%d,"source":"ACME"}
            """.formatted(seq, ts((int) seq), ts((int) seq), account, amount, seq++));
    }

    ObjectNode verdict(long ref, String v) {
        ObjectNode e = com.nightwatch.TestEvents.verdict("S", seq++);
        e.put("ref_seq", ref).put("verdict", v);
        return e;
    }

    static long bal(JsonNode r) {
        return r.get("balance_after").asLong();
    }

    static String dec(JsonNode r) {
        return r.get("decision").asText();
    }

    static String reasons(JsonNode r) {
        return r.get("reason_codes").toString();
    }

    @Test
    void approveDebitsAndReportsFacts() {
        JsonNode r = send(tr("A-1", 15000, "x"));
        assertEquals("APPROVE", dec(r));
        assertEquals("[\"NONE\"]", reasons(r));
        assertEquals(65000, bal(r));
        assertEquals("[]", r.get("actions").toString());
        assertEquals("{\"counterparty.confirmed_fraud\":false}", r.get("facts").toString());
        assertFalse(r.get("explanation").asText().isEmpty());
    }

    @Test
    void insufficientFunds() {
        JsonNode r = send(tr("A-1", 80001, "HOLD"));
        assertEquals("DECLINE", dec(r));
        assertEquals("[\"INSUFFICIENT_FUNDS\"]", reasons(r));
        assertEquals("[]", r.get("matched_rules").toString());
        assertEquals("{}", r.get("facts").toString());
        assertEquals(80000, bal(r));
        assertEquals("APPROVE", dec(send(tr("A-1", 80000, "x")))); // exactly the balance is fine
        assertEquals(1, bal(send(salary("A-1", 1))), "balance was exactly 0");
    }

    @Test
    void declineWithoutFreezeChangesNothing() {
        JsonNode r = send(tr("A-1", 1000, "DECLINE"));
        assertEquals("DECLINE", dec(r));
        assertEquals("[\"R-D\"]", r.get("matched_rules").toString());
        assertEquals("[]", r.get("actions").toString());
        assertEquals(80000, bal(r));
        assertEquals("APPROVE", dec(send(tr("A-1", 1000, "x"))));
    }

    @Test
    void freezeThenAccountFrozenButMoneyInStillCredits() {
        JsonNode f = send(tr("A-1", 1000, "FREEZE"));
        assertEquals("DECLINE", dec(f));
        assertEquals("[{\"type\":\"FREEZE\",\"account_id\":\"A-1\"}]", f.get("actions").toString());
        assertEquals(80000, bal(f));
        JsonNode r = send(tr("A-1", 10, "HOLD"));
        assertEquals("DECLINE", dec(r));
        assertEquals("[\"ACCOUNT_FROZEN\"]", reasons(r));
        assertEquals("[]", r.get("matched_rules").toString());
        assertEquals("[]", r.get("actions").toString());
        assertEquals("{}", r.get("facts").toString());
        JsonNode in = send(salary("A-1", 500));
        assertEquals("APPROVE", dec(in));
        assertEquals(80500, bal(in));
        assertEquals("[\"ACCOUNT_FROZEN\"]", reasons(send(tr("A-1", 10, "x"))));
        assertEquals("APPROVE", dec(send(tr("A-2", 10, "x"))), "other accounts unaffected");
    }

    @Test
    void holdThenFraudReleases() {
        long h = seq;
        assertEquals(70000, bal(send(tr("A-1", 10000, "HOLD"))));
        assertEquals(Response.PLAIN_ACK, Json.write(send(verdict(h, "FRAUD"))));
        assertEquals(79000, bal(send(tr("A-1", 1000, "x"))));
        send(verdict(h, "FRAUD"));   // repeated: nothing
        send(verdict(h, "LEGIT"));   // already resolved: nothing
        assertEquals(78000, bal(send(tr("A-1", 1000, "x"))));
    }

    @Test
    void holdThenLegitCapturesAndCreditsInternalReceiver() {
        long h = seq;
        JsonNode r = send(internal(10000, "HOLD"));
        assertEquals("HOLD", dec(r));
        assertEquals(70000, bal(r));
        assertEquals(1001, bal(send(salary("A-2", 1))), "held INTERNAL does not credit receiver yet");
        send(verdict(h, "LEGIT"));
        assertEquals(11002, bal(send(salary("A-2", 1))));
        assertEquals(69000, bal(send(tr("A-1", 1000, "x"))), "captured stays debited");
        send(verdict(h, "LEGIT"));
        send(verdict(h, "FRAUD"));
        assertEquals(11003, bal(send(salary("A-2", 1))));
        assertEquals(68000, bal(send(tr("A-1", 1000, "x"))));
    }

    @Test
    void approvedInternalCreditsReceiverImmediately() {
        assertEquals(75000, bal(send(internal(5000, "x"))));
        assertEquals(6001, bal(send(salary("A-2", 1))));
    }

    @Test
    void verdictOnNonHoldHasNoMoneyEffectButConfirmsPayee() {
        long t = seq;
        assertEquals(79000, bal(send(tr("A-1", 1000, "x"))));
        long login = seq;
        send(login("S", seq++));
        send(verdict(t, "FRAUD"));
        send(verdict(login, "FRAUD"));     // non-money
        send(verdict(9999, "FRAUD"));      // future / never processed
        send(verdict(1, "LEGIT"));         // SESSION_START
        JsonNode r = send(tr("A-1", 1000, "x"));
        assertEquals(78000, bal(r));
        assertEquals("{\"counterparty.confirmed_fraud\":true}", r.get("facts").toString());
    }

    @Test
    void legitVerdictDoesNotConfirmPayee() {
        long t = seq;
        send(tr("A-1", 1000, "x"));
        send(verdict(t, "LEGIT"));
        assertEquals("{\"counterparty.confirmed_fraud\":false}", send(tr("A-1", 1, "x")).get("facts").toString());
    }

    @Test
    void holdCapacityPerHourNeverReturnsAndResetsNextHour() {
        List<Long> holds = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            holds.add(seq);
            assertEquals("HOLD", dec(send(tr("A-1", 1000, "HOLD"))));
        }
        JsonNode over = send(tr("A-1", 1000, "HOLD"));
        assertEquals("APPROVE", dec(over));
        assertEquals("[\"HOLD_CAPACITY_EXCEEDED\"]", reasons(over));
        assertEquals("[\"R-H\"]", over.get("matched_rules").toString());
        assertEquals("{\"counterparty.confirmed_fraud\":false}", over.get("facts").toString());
        assertEquals(74000, bal(over), "capacity-exceeded approve debits");
        send(verdict(holds.get(0), "FRAUD"));  // releases money, not capacity
        JsonNode again = send(tr("A-1", 1000, "HOLD"));
        assertEquals("[\"HOLD_CAPACITY_EXCEEDED\"]", reasons(again));
        assertEquals(74000, bal(again));
        ObjectNode nextHour = tr("A-1", 1000, "HOLD");
        nextHour.put("ts", "2026-12-11T00:05:00+06:00").put("received_at", "2026-12-11T00:05:00+06:00");
        JsonNode h = send(nextHour);
        assertEquals("HOLD", dec(h));
        assertEquals(73000, bal(h));
    }

    @Test
    void thirtyConcurrentShuffledTransfersMatchSequential() throws Exception {
        List<ObjectNode> events = new ArrayList<>();
        for (int i = 0; i < 30; i++) {
            ObjectNode t = transfer("S", 2 + i);
            t.put("amount", 5000 + i * 7).put("memo", i % 5 == 0 ? "HOLD" : "x");
            events.add(t);
        }
        // sequential reference on a fresh night
        EventGateway ref = gateway(ENGINE, FACTS);
        ref.handle(Json.write(start("S", 1500)));
        List<String> expected = new ArrayList<>();
        for (ObjectNode e : events) expected.add(ref.handle(Json.write(e)).body());

        for (int round = 0; round < 3; round++) {
            EventGateway g = gateway(ENGINE, FACTS);
            g.handle(Json.write(start("S", 1500)));
            List<Integer> order = new ArrayList<>();
            for (int i = 0; i < 30; i++) order.add(i);
            Collections.shuffle(order, new Random(round));
            Map<Integer, CompletableFuture<Response>> got = new LinkedHashMap<>();
            try (ExecutorService ex = Executors.newVirtualThreadPerTaskExecutor()) {
                for (int i : order) {
                    String body = Json.write(events.get(i));
                    got.put(i, CompletableFuture.supplyAsync(() -> g.handle(body), ex));
                }
                for (int i = 0; i < 30; i++) {
                    Response r = got.get(i).get(5, TimeUnit.SECONDS);
                    assertEquals(200, r.status());
                    assertEquals(expected.get(i), r.body(), "seq " + (2 + i));
                    assertTrue(Json.parseObject(r.body()).get("balance_after").asLong() >= 0);
                }
            }
        }
        long declined = expected.stream().filter(b -> b.contains("INSUFFICIENT_FUNDS")).count();
        assertTrue(declined > 0, "the rush must drain the account");
    }
}
