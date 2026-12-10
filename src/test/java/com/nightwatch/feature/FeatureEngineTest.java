package com.nightwatch.feature;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.nightwatch.validate.Json;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class FeatureEngineTest {
    List<HistoryEvent> history;
    long seq;

    @BeforeEach
    void setUp() {
        history = new ArrayList<>();
        seq = 1;
    }

    /** Minimal event at 2026-12-10T<time>+06:00 with extra fields as JSON object body. */
    HistoryEvent ev(String type, String time, String fields) {
        String json = "{\"seq\":" + (seq++) + ",\"type\":\"" + type + "\",\"ts\":\"2026-12-10T" + time + "+06:00\""
                + (fields.isEmpty() ? "" : "," + fields) + "}";
        return HistoryEvent.of(Json.parseObject(json));
    }

    void past(String type, String time, String fields) {
        history.add(ev(type, time, fields));
    }

    Optional<JsonNode> f(String name, HistoryEvent current) {
        return FeatureEngine.compute(FeatureCatalog.get(name), history, current);
    }

    static final String A1 = "\"account_id\":\"A-1\",\"customer\":{\"id\":\"C-1\"}";

    @Test
    void windowEdgesBothEndsIncluded() {
        past("TRANSFER", "22:50:00", A1 + ",\"amount\":10");   // exactly 10 min before -> in
        past("TRANSFER", "22:49:59", A1 + ",\"amount\":10");   // 10 min + 1 s before -> out (added second, still earlier ts)
        HistoryEvent cur = ev("TRANSFER", "23:00:00", A1 + ",\"amount\":5");
        assertEquals(1, f("f.out_count_10m", cur).get().asInt());
        assertEquals(20, f("f.out_sum_15m", cur).get().asInt());
        assertEquals(2, f("f.out_count_15m", cur).get().asInt());
    }

    @Test
    void windowMinusOneSecondExcluded() {
        past("LOGIN", "22:14:59", "\"customer\":{\"id\":\"C-1\"},\"success\":false");
        past("LOGIN", "22:15:00", "\"customer\":{\"id\":\"C-1\"},\"success\":false");
        past("LOGIN", "22:30:00", "\"customer\":{\"id\":\"C-1\"},\"success\":true");
        HistoryEvent cur = ev("TRANSFER", "23:00:00", A1);
        assertEquals(1, f("f.failed_logins_45m", cur).get().asInt());
        assertEquals(2, f("f.failed_logins_60m", cur).get().asInt());
        assertEquals(30, f("f.mins_since_login", cur).get().asInt());
        assertEquals(45, f("f.mins_since_fail", cur).get().asInt());
    }

    @Test
    void minsSinceRoundsDown() {
        past("SIM_SWAP", "22:44:01", "\"customer\":{\"id\":\"C-1\"}");
        HistoryEvent cur = ev("TRANSFER", "23:00:00", A1);
        assertEquals(15, f("f.mins_since_sim_swap", cur).get().asInt()); // 15 min 59 s
    }

    @Test
    void missingKeyOnCurrentEventIsMissingEvenForCounts() {
        past("CARD_TXN", "22:59:00", A1 + ",\"card_id\":\"K-1\",\"amount\":5");
        HistoryEvent transfer = ev("TRANSFER", "23:00:00", A1 + ",\"amount\":5");
        assertTrue(f("f.card_30m", transfer).isEmpty());
        assertTrue(f("f.dev_big_60m", ev("MFS_CASHOUT", "23:00:00", A1 + ",\"amount\":50000")).isEmpty());
    }

    @Test
    void pastEventWithoutKeyNeverCounts() {
        past("LOGIN", "22:59:00", "\"customer\":{\"id\":\"C-1\"},\"success\":false");          // no device_id
        past("LOGIN", "22:59:30", "\"customer\":{\"id\":\"C-1\"},\"device_id\":\"D-1\",\"success\":false");
        HistoryEvent cur = ev("TRANSFER", "23:00:00", A1 + ",\"device_id\":\"D-1\"");
        assertEquals(1, f("f.dev_fail_30m", cur).get().asInt());
    }

    @Test
    void emptyValues() {
        HistoryEvent cur = ev("TRANSFER", "23:00:00", A1 + ",\"amount\":5,\"counterparty\":{\"account_id\":\"X\"}");
        assertEquals(0, f("f.out_count_10m", cur).get().asInt());
        assertEquals(0, f("f.out_sum_60m", cur).get().asInt());
        assertEquals(0, f("f.payers_60m", cur).get().asInt());
        assertTrue(f("f.tr_max_60m", cur).isEmpty());
        assertTrue(f("f.last_memo", cur).isEmpty());
        assertTrue(f("f.mins_since_out", cur).isEmpty());
    }

    @Test
    void lastFieldDoesNotFallBack() {
        past("TRANSFER", "22:00:00", A1 + ",\"memo\":\"old\"");
        past("TRANSFER", "22:10:00", A1);                       // latest has no memo
        HistoryEvent cur = ev("TRANSFER", "23:00:00", A1);
        assertTrue(f("f.last_memo", cur).isEmpty());
        past("MFS_CASHOUT", "22:20:00", A1 + ",\"memo\":\"cash\"");
        assertEquals("cash", f("f.last_out_memo", cur).get().asText());
        assertTrue(f("f.last_memo", cur).isEmpty());
        past("TRANSFER", "22:30:00", A1 + ",\"memo\":null");
        assertTrue(f("f.last_out_memo", cur).isEmpty());
    }

    @Test
    void currentCountsFeatures() {
        past("TRANSFER", "22:45:00", A1 + ",\"amount\":100");
        HistoryEvent cur = ev("TRANSFER", "23:00:00", A1 + ",\"amount\":7");
        assertEquals(107, f("f.out_sum_30m_inc", cur).get().asInt());
        assertEquals(100, f("f.out_sum_30m", cur).get().asInt());

        HistoryEvent cash = ev("MFS_CASHOUT", "23:00:00", A1 + ",\"amount\":7,\"agent_id\":\"G-1\"");
        assertEquals(1, f("f.agents_90m", cash).get().asInt());   // only the current one
        assertEquals(0, f("f.cashouts_10m", cash).get().asInt());

        HistoryEvent card = ev("CARD_TXN", "23:00:00", A1 + ",\"card_id\":\"K\",\"amount\":900");
        assertEquals(900, f("f.card_max_120m", card).get().asInt());
        assertTrue(f("f.card_max_30m", card).isEmpty());
        // includes-current only if the current type is listed
        assertEquals(100, f("f.out_sum_30m_inc", ev("LOGIN", "23:00:00", A1 + ",\"amount\":5")).get().asInt());
    }

    @Test
    void sendersToPayeeCountDistinctAccountsIncludingCurrent() {
        String cp = ",\"counterparty\":{\"account_id\":\"X-9\"}";
        past("TRANSFER", "22:50:00", "\"account_id\":\"A-1\"" + cp);
        past("TRANSFER", "22:51:00", "\"account_id\":\"A-1\"" + cp);
        past("TRANSFER", "22:52:00", "\"account_id\":\"A-2\"" + cp);
        past("TRANSFER", "22:53:00", "\"account_id\":\"A-4\",\"counterparty\":{\"account_id\":\"X-8\"}");
        HistoryEvent cur = ev("TRANSFER", "23:00:00", "\"account_id\":\"A-3\"" + cp);
        assertEquals(3, f("f.senders_15m", cur).get().asInt());
        assertEquals(2, f("f.payers_60m", cur).get().asInt());
        HistoryEvent again = ev("TRANSFER", "23:00:00", "\"account_id\":\"A-1\"" + cp);
        assertEquals(2, f("f.senders_to_cp_60m", again).get().asInt());
    }

    @Test
    void distinctTreatsDifferentTypesAsDifferent() {
        past("MFS_CASHOUT", "22:50:00", A1 + ",\"agent_id\":\"7\"");
        past("MFS_CASHOUT", "22:51:00", A1 + ",\"agent_id\":7");
        past("MFS_CASHOUT", "22:52:00", A1 + ",\"agent_id\":\"7\"");
        past("MFS_CASHOUT", "22:53:00", A1);                   // no agent: not a value
        HistoryEvent cur = ev("MFS_CASHOUT", "23:00:00", A1 + ",\"agent_id\":true");
        assertEquals(3, f("f.agents_90m", cur).get().asInt());
    }

    @Test
    void filtersAndKeys() {
        String dev = "\"customer\":{\"id\":\"C-1\"},\"device_id\":\"D-1\"";
        past("TRANSFER", "22:30:00", dev + ",\"amount\":10000");
        past("TRANSFER", "22:31:00", dev + ",\"amount\":9999");
        past("LOGIN", "22:32:00", "\"customer\":{\"id\":\"C-2\"},\"device_id\":\"D-1\",\"success\":\"false\"");
        past("CARD_TXN", "22:55:00", A1 + ",\"card_id\":\"K\",\"amount\":100");
        past("CARD_TXN", "22:56:00", A1 + ",\"card_id\":\"K\",\"amount\":101");
        HistoryEvent cur = ev("TRANSFER", "23:00:00", dev + ",\"amount\":1");
        assertEquals(1, f("f.dev_big_60m", cur).get().asInt());
        assertEquals(2, f("f.dev_people_60m", cur).get().asInt());
        assertEquals(0, f("f.dev_fail_30m", cur).get().asInt(), "\"false\" string is not false");
        HistoryEvent card = ev("CARD_TXN", "23:00:00", A1 + ",\"card_id\":\"K\",\"amount\":1");
        assertEquals(1, f("f.small_card_10m", card).get().asInt());
        assertEquals(101, f("f.card_max_30m", card).get().asInt());
    }

    @Test
    void outNewSumOnlyNewPayeesAndCustAmtSkipsEventsWithoutAmount() {
        past("TRANSFER", "22:00:00", A1 + ",\"amount\":100,\"counterparty\":{\"first_seen\":null}");
        past("TRANSFER", "22:01:00", A1 + ",\"amount\":200,\"counterparty\":{\"first_seen\":\"2025-01-01\"}");
        past("TRANSFER", "22:02:00", A1 + ",\"amount\":300,\"counterparty\":{}");
        past("LOGIN", "22:03:00", "\"customer\":{\"id\":\"C-1\"}");
        HistoryEvent cur = ev("TRANSFER", "23:00:00", A1 + ",\"amount\":1");
        assertEquals(400, f("f.out_new_sum_90m", cur).get().asInt());
        assertEquals(600, f("f.cust_amt_60m", cur).get().asInt());
    }

    @Test
    void undefinedFeatureIsNotInCatalog() {
        assertNull(FeatureCatalog.get("f.failed_logins_15m"));
        assertNull(FeatureCatalog.get("f.out_count_60m"));
        assertNotNull(FeatureCatalog.get("f.out_cnt_60m"));
        assertEquals(49, FeatureCatalog.names().size()); // 37 rows, {N} expanded
    }
}
