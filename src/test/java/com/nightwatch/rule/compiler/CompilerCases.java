package com.nightwatch.rule.compiler;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** Test cases from compiler_cases.json and a semantic comparison of compiled rules. */
final class CompilerCases {
    record Case(String name, String text, JsonNode expected) {}

    private static final JsonNodeFactory F = JsonNodeFactory.instance;

    /** Every keyword of Rule Language §2. Any other fact name is "undefined" and reads as missing. */
    static final Set<String> KNOWN = new HashSet<>(List.of(
            "event.type", "event.amount", "event.account_id", "event.customer.id", "event.customer.segment",
            "event.customer.age_band", "event.customer.account_age_days", "event.customer.last_active_days",
            "event.customer.avg_monthly_out", "event.customer.home_geo", "event.geo", "event.device_id", "event.rail",
            "event.memo", "event.counterparty.account_id", "event.counterparty.bank", "event.counterparty.name",
            "event.counterparty.first_seen", "event.agent_id", "event.card_id", "event.merchant.id",
            "event.merchant.category", "event.merchant.country", "event.entry_mode", "event.biller_category",
            "event.source", "event.source_country", "event.success", "event.old_device_id", "event.new_device_id",
            "event.method", "event.beneficiary.account_id", "event.beneficiary.bank", "event.beneficiary.name",
            "event.ref_seq", "event.verdict",
            "account.balance", "txn.hour", "txn.geo_is_home", "txn.amount_pct_of_monthly_avg", "counterparty.is_new",
            "counterparty.first_seen_days", "counterparty.confirmed_fraud", "counterparty.mins_since_beneficiary_add",
            "f.agents_90m", "f.bills_20m", "f.card_30m", "f.card_cnt_5m", "f.card_count_10m", "f.card_max_120m",
            "f.card_max_30m", "f.card_txn_15m", "f.cash_count_60m", "f.cash_max_45m", "f.cashouts_10m",
            "f.cp_senders_30m", "f.cust_amt_60m", "f.dev_big_60m", "f.dev_fail_30m", "f.dev_people_60m",
            "f.devices_60m", "f.failed_25m", "f.failed_logins_20m", "f.failed_logins_30m", "f.failed_logins_45m",
            "f.failed_logins_60m", "f.last_memo", "f.last_out_memo", "f.last_reset_method",
            "f.mins_since_device_change", "f.mins_since_fail", "f.mins_since_login", "f.mins_since_out",
            "f.mins_since_reset", "f.mins_since_sim_swap", "f.new_device", "f.out_cnt_60m", "f.out_count_10m",
            "f.out_count_15m", "f.out_count_20m", "f.out_count_25m", "f.out_count_30m", "f.out_new_sum_90m",
            "f.out_sum_30m_inc", "f.out_sum_15m", "f.out_sum_30m", "f.out_sum_60m", "f.out_sum_90m", "f.payers_60m",
            "f.senders_15m", "f.senders_to_cp_60m", "f.small_card_10m", "f.tr_max_60m"));

    private CompilerCases() {}

    static List<Case> load() throws Exception {
        try (InputStream in = CompilerCases.class.getResourceAsStream("/compiler_cases.json")) {
            JsonNode arr = LlmRuleCompiler.MAPPER.readTree(in);
            List<Case> out = new ArrayList<>();
            for (JsonNode c : arr) out.add(new Case(c.get("name").asText(), c.get("text").asText(), c.get("expected")));
            return out;
        }
    }

    /** Canonical form of {when, then, stop}: same meaning gives the same JSON. */
    static JsonNode canonical(JsonNode rule) {
        ObjectNode o = F.objectNode();
        o.set("when", canon(rule.get("when")));
        JsonNode t = rule.get("then");
        ObjectNode then = o.putObject("then");
        then.put("decision", t.path("decision").asText());
        then.put("reason", t.path("reason").asText());
        then.put("freeze", t.path("freeze").asBoolean(false));
        o.put("stop", rule.path("stop").asBoolean());
        return o;
    }

    /**
     * Single-child all/any is its child; nested groups of the same kind are flattened; children are
     * order-independent; an undefined fact name is only "undefined" (any such name reads as missing).
     */
    static JsonNode canon(JsonNode c) {
        for (String kind : List.of("all", "any")) {
            if (c.has(kind)) {
                List<JsonNode> kids = new ArrayList<>();
                for (JsonNode k : c.get(kind)) {
                    JsonNode ck = canon(k);
                    if (ck.has(kind)) ck.get(kind).forEach(kids::add);
                    else kids.add(ck);
                }
                if (kids.size() == 1) return kids.get(0);
                kids.sort(Comparator.comparing(JsonNode::toString));
                ObjectNode g = F.objectNode();
                ArrayNode a = g.putArray(kind);
                kids.forEach(a::add);
                return g;
            }
        }
        if (c.has("not")) {
            ObjectNode n = F.objectNode();
            n.set("not", canon(c.get("not")));
            return n;
        }
        ObjectNode leaf = F.objectNode();
        String fact = c.path("fact").asText();
        leaf.put("fact", KNOWN.contains(fact) ? fact : "<undefined>");
        String op = c.path("op").asText();
        leaf.put("op", op);
        if (op.equals("is_missing") || c.get("value") == null) leaf.putNull("value");
        else leaf.set("value", c.get("value"));
        return leaf;
    }
}
