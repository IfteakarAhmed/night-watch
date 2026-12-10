package com.nightwatch.pipeline;

import static com.nightwatch.TestEvents.*;
import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.nightwatch.feature.SessionFactResolver;
import com.nightwatch.replay.FixedRuleCompiler;
import com.nightwatch.rule.DefaultRuleEngine;
import com.nightwatch.validate.Json;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** History, built-ins and facts through the whole pipeline with real features. */
class FactsIntegrationTest {
    static final Map<String, JsonNode> RULES = new HashMap<>();

    static {
        put("R-HOLD-BIG", "{\"id\":\"R-HOLD-BIG\",\"when\":{\"fact\":\"event.amount\",\"op\":\"gte\",\"value\":30000},"
                + "\"then\":{\"decision\":\"HOLD\",\"reason\":\"MULE_ACTIVITY\"},\"stop\":false}");
        put("R-FACTS", "{\"id\":\"R-FACTS\",\"when\":{\"all\":[{\"fact\":\"account.balance\",\"op\":\"lt\",\"value\":0},"
                + "{\"fact\":\"f.out_count_30m\",\"op\":\"gte\",\"value\":0},{\"fact\":\"txn.hour\",\"op\":\"gte\",\"value\":0},"
                + "{\"fact\":\"txn.geo_is_home\",\"op\":\"eq\",\"value\":true},"
                + "{\"fact\":\"txn.amount_pct_of_monthly_avg\",\"op\":\"gte\",\"value\":0},"
                + "{\"fact\":\"counterparty.first_seen_days\",\"op\":\"gte\",\"value\":0},"
                + "{\"fact\":\"counterparty.mins_since_beneficiary_add\",\"op\":\"gte\",\"value\":0},"
                + "{\"fact\":\"f.failed_logins_20m\",\"op\":\"gte\",\"value\":0}]},"
                + "\"then\":{\"decision\":\"DECLINE\",\"reason\":\"NONE\"},\"stop\":false}");
        put("R-NEW", "{\"id\":\"R-NEW\",\"when\":{\"fact\":\"f.devices_60m\",\"op\":\"gte\",\"value\":99},"
                + "\"then\":{\"decision\":\"DECLINE\",\"reason\":\"NONE\"},\"stop\":false}");
    }

    static void put(String id, String json) {
        RULES.put(id, Json.parseObject(json));
    }

    EventGateway gw = gateway(new FixedRuleCompiler(RULES), new DefaultRuleEngine(), SessionFactResolver.factory());

    static ObjectNode withRules(ObjectNode start, String... ids) {
        var arr = ((ObjectNode) start.get("config").get("rules")).putArray("rules");
        int p = 1;
        for (String id : ids) arr.addObject().put("id", id).put("priority", p++).put("enabled", true).put("text", "x");
        return start;
    }

    JsonNode send(ObjectNode e) {
        Response r = gw.handle(Json.write(e));
        assertEquals(200, r.status(), r.body());
        return Json.parseObject(r.body());
    }

    @Test
    void historyIncludesDeclinedAndNonMoneyEventsAndBalanceExcludesHolds() {
        send(withRules(start("S", 1500), "R-HOLD-BIG", "R-FACTS"));
        send(login("S", 2));                                             // failed login, C-1, 23:02
        ObjectNode big = transfer("S", 3);
        big.put("amount", 40000);
        assertEquals("HOLD", send(big).get("decision").asText());       // 80000 -> 40000 available
        ObjectNode tooBig = transfer("S", 4);
        tooBig.put("amount", 50000);
        assertEquals("[\"INSUFFICIENT_FUNDS\"]", send(tooBig).get("reason_codes").toString());
        send(beneficiaryAdd("S", 5));                                    // X-9 at 23:05
        ObjectNode t = transfer("S", 10);                               // seqs 6-9 missing -> sent after
        for (int s = 6; s <= 9; s++) send(login("S", s));
        ((ObjectNode) t.get("counterparty")).put("account_id", "X-9").put("first_seen", "2026-12-01");
        t.put("geo", "Rajshahi").put("amount", 3000);
        JsonNode r = send(t);
        JsonNode f = r.get("facts");
        assertEquals(40000, f.get("account.balance").asInt(), "available balance excludes the open hold");
        assertEquals(2, f.get("f.out_count_30m").asInt(), "held and declined transfers both count");
        assertEquals(23, f.get("txn.hour").asInt());
        assertTrue(f.get("txn.geo_is_home").asBoolean());
        assertEquals(10, f.get("txn.amount_pct_of_monthly_avg").asInt());
        assertEquals(9, f.get("counterparty.first_seen_days").asInt());
        assertEquals(5, f.get("counterparty.mins_since_beneficiary_add").asInt());
        assertEquals(5, f.get("f.failed_logins_20m").asInt());
        assertEquals(8, f.size());
        assertEquals("APPROVE", r.get("decision").asText());
        assertEquals(37000, r.get("balance_after").asInt());
    }

    @Test
    void rulesUpdateSeesFullHistory() {
        send(withRules(start("S", 1500), "R-HOLD-BIG"));
        ObjectNode l2 = login("S", 2);
        l2.put("device_id", "D-A");
        send(l2);
        ObjectNode l3 = login("S", 3);
        l3.put("device_id", "D-B");
        send(l3);
        JsonNode first = send(transfer("S", 4));
        assertEquals("{}", first.get("facts").toString(), "R-HOLD-BIG reads only event.*");
        ObjectNode upd = parse("""
            {"session_id":"S","seq":5,"type":"RULES_UPDATE","ts":"%s","received_at":"%s",
             "rules":{"version":"R-2","default":{"decision":"APPROVE","reason":"NONE"},
               "rules":[{"id":"R-NEW","priority":1,"enabled":true,"text":"x"}]}}
            """.formatted(ts(5), ts(5)));
        assertEquals(Response.ack(), gw.handle(Json.write(upd)));
        JsonNode r = send(transfer("S", 6));
        assertEquals("{\"f.devices_60m\":2}", r.get("facts").toString());
    }
}
