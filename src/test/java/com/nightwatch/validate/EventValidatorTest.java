package com.nightwatch.validate;

import static com.nightwatch.TestEvents.*;
import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.nightwatch.pipeline.EventGateway;
import com.nightwatch.pipeline.Response;
import java.util.function.Consumer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** One or more cases per §8.4 error code, through the full gateway. */
class EventValidatorTest {
    EventGateway gw;

    @BeforeEach
    void setUp() {
        gw = gateway();
        assertEquals(200, gw.handle(Json.write(start("S", 1500))).status());
    }

    Response send(ObjectNode e) {
        return gw.handle(Json.write(e));
    }

    void expect(int status, String code, Response r) {
        assertEquals(status, r.status(), r.body());
        assertEquals("{\"error\":\"" + code + "\"}", r.body());
    }

    void broken(String code, ObjectNode base, Consumer<ObjectNode> breakIt) {
        breakIt.accept(base);
        expect(400, code, send(base));
    }

    @Test
    void malformedJson() {
        for (String b : new String[] {"", "not json", "[1,2]", "42", "\"s\"", "{\"a\":1} {}", "{\"a\":", "null"}) {
            expect(400, "MALFORMED_JSON", gw.handle(b));
        }
        expect(400, "MALFORMED_JSON", gw.handle(null));
    }

    @Test
    void missingField() {
        broken("MISSING_FIELD", login("S", 2), e -> e.remove("session_id"));
        broken("MISSING_FIELD", login("S", 2), e -> e.putNull("seq"));
        broken("MISSING_FIELD", login("S", 2), e -> e.remove("received_at"));
        broken("MISSING_FIELD", login("S", 2), e -> e.remove("success"));
        broken("MISSING_FIELD", login("S", 2), e -> e.putNull("device_id"));
        broken("MISSING_FIELD", login("S", 2), e -> ((ObjectNode) e.get("customer")).remove("home_geo"));
        broken("MISSING_FIELD", transfer("S", 2), e -> ((ObjectNode) e.get("counterparty")).remove("first_seen"));
        broken("MISSING_FIELD", transfer("S", 2), e -> e.remove("counterparty"));
        broken("MISSING_FIELD", cardTxn("S", 2), e -> ((ObjectNode) e.get("merchant")).remove("country"));
        broken("MISSING_FIELD", verdict("S", 2), e -> e.remove("ref_seq"));
        broken("MISSING_FIELD", beneficiaryAdd("S", 2), e -> ((ObjectNode) e.get("beneficiary")).putNull("bank"));
    }

    @Test
    void invalidField() {
        broken("INVALID_FIELD", transfer("S", 2), e -> e.put("amount", 15000.0));
        broken("INVALID_FIELD", transfer("S", 2), e -> e.put("amount", true));
        broken("INVALID_FIELD", transfer("S", 2), e -> e.put("amount", "15000"));
        broken("INVALID_FIELD", transfer("S", 2), e -> e.put("amount", 0));
        broken("INVALID_FIELD", transfer("S", 2), e -> e.put("amount", -5));
        broken("INVALID_FIELD", transfer("S", 2), e -> e.put("rail", "SWIFT"));
        broken("INVALID_FIELD", transfer("S", 2), e -> e.put("memo", 7));
        broken("INVALID_FIELD", transfer("S", 2), e -> ((ObjectNode) e.get("counterparty")).put("first_seen", "2026-02-30"));
        broken("INVALID_FIELD", transfer("S", 2), e -> ((ObjectNode) e.get("counterparty")).put("first_seen", "2026/01/01"));
        broken("INVALID_FIELD", transfer("S", 2), e -> e.put("counterparty", "X-1"));
        broken("INVALID_FIELD", login("S", 2), e -> e.put("success", "true"));
        broken("INVALID_FIELD", login("S", 2), e -> e.put("success", 1));
        broken("INVALID_FIELD", login("S", 2), e -> e.put("seq", 0));
        broken("INVALID_FIELD", login("S", 2), e -> e.put("seq", 2.0));
        broken("INVALID_FIELD", login("S", 2), e -> e.put("seq", "2"));
        broken("INVALID_FIELD", login("S", 2), e -> e.put("session_id", 5));
        broken("INVALID_FIELD", login("S", 2), e -> e.put("type", 5));
        broken("INVALID_FIELD", login("S", 2), e -> e.put("ts", "2026-12-10T23:02:00Z"));
        broken("INVALID_FIELD", login("S", 2), e -> e.put("ts", "2026-12-10 23:02:00+06:00"));
        broken("INVALID_FIELD", login("S", 2), e -> e.put("ts", "2026-12-10T25:02:00+06:00"));
        broken("INVALID_FIELD", login("S", 2), e -> e.put("ts", "2026-02-29T23:02:00+06:00"));
        broken("INVALID_FIELD", login("S", 2), e -> e.put("received_at", "2026-12-10T23:02:00.5+06:00"));
        broken("INVALID_FIELD", login("S", 2), e -> ((ObjectNode) e.get("customer")).put("segment", "salaried"));
        broken("INVALID_FIELD", login("S", 2), e -> ((ObjectNode) e.get("customer")).put("age_band", "60"));
        broken("INVALID_FIELD", login("S", 2), e -> ((ObjectNode) e.get("customer")).put("account_age_days", 1.5));
        broken("INVALID_FIELD", cardTxn("S", 2), e -> e.put("entry_mode", "ATM"));
        broken("INVALID_FIELD", verdict("S", 2), e -> e.put("verdict", "MAYBE"));
        broken("INVALID_FIELD", verdict("S", 2), e -> e.put("ref_seq", "2"));
    }

    @Test
    void optionalMemoAndNullFirstSeenAreValid() {
        ObjectNode t = transfer("S", 2);
        t.remove("memo");
        assertEquals(200, send(t).status());
        ObjectNode t3 = transfer("S", 3);
        t3.putNull("memo");
        ((ObjectNode) t3.get("counterparty")).put("first_seen", "2024-02-29");
        assertEquals(200, send(t3).status());
        ObjectNode neg = login("S", 5);
        ((ObjectNode) neg.get("customer")).put("avg_monthly_out", -1); // not forbidden by the spec
        ObjectNode l = login("S", 4);
        l.put("extra_unknown_field", 123);
        assertEquals(200, send(l).status());
        assertEquals(200, send(neg).status());
    }

    @Test
    void unknownType() {
        broken("UNKNOWN_TYPE", login("S", 2), e -> e.put("type", "WIRE"));
        broken("UNKNOWN_TYPE", login("S", 2), e -> e.put("type", "login"));
    }

    @Test
    void unknownSession() {
        expect(400, "UNKNOWN_SESSION", send(login("NOPE", 2)));
        // UNKNOWN_SESSION is checked before type fields
        ObjectNode e = login("NOPE", 2);
        e.remove("success");
        expect(400, "UNKNOWN_SESSION", send(e));
    }

    @Test
    void unknownAccount() {
        broken("UNKNOWN_ACCOUNT", transfer("S", 2), e -> e.put("account_id", "A-999"));
        broken("UNKNOWN_ACCOUNT", cardTxn("S", 2), e -> e.put("account_id", "A-999"));
        broken("UNKNOWN_ACCOUNT", transfer("S", 2), e -> e.put("rail", "INTERNAL"));
        ObjectNode internal = transfer("S", 2);
        internal.put("rail", "INTERNAL");
        ((ObjectNode) internal.get("counterparty")).put("account_id", "A-2");
        assertEquals(200, send(internal).status());
    }

    @Test
    void invalidSessionStartDoesNotCreateSession() {
        ObjectNode s = start("S2", 1500);
        ((ObjectNode) s.get("config")).remove("accounts");
        expect(400, "MISSING_FIELD", send(s));
        expect(400, "UNKNOWN_SESSION", send(login("S2", 2)));
    }
}
