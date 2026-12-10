package com.nightwatch.feature;

import static com.nightwatch.feature.FeatureSpec.Agg.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.nightwatch.feature.FeatureSpec.Agg;
import java.math.BigInteger;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;

/** Every feature of the keyword table (Rule Language §2) as data. Any other f.* name is undefined (missing). */
public final class FeatureCatalog {
    static final String ACCT = "account_id";
    static final String CUST = "customer.id";
    static final String CARD = "card_id";
    static final String DEV = "device_id";
    static final String CP = "counterparty.account_id";
    static final int ALL = -1;

    static final Set<String> OUT4 = Set.of("TRANSFER", "MFS_CASHOUT", "CARD_TXN", "BILL_PAY");
    static final Set<String> TRANSFER = Set.of("TRANSFER");
    static final Set<String> CASHOUT = Set.of("MFS_CASHOUT");
    static final Set<String> CARD_TXN = Set.of("CARD_TXN");
    static final Set<String> LOGIN = Set.of("LOGIN");

    static final Predicate<ObjectNode> ANY = e -> true;
    static final Predicate<ObjectNode> FAILED = e -> isBool(e, "success", false);
    static final Predicate<ObjectNode> SUCCEEDED = e -> isBool(e, "success", true);
    static final Predicate<ObjectNode> AMOUNT_GE_10000 = e -> amountCmp(e, 10000) >= 0;
    static final Predicate<ObjectNode> AMOUNT_LE_100 = e -> { int c = amountCmp(e, 100); return c != Integer.MIN_VALUE && c <= 0; };
    static final Predicate<ObjectNode> FIRST_SEEN_MISSING = e -> Values.path(e, "counterparty.first_seen") == null;

    private static final Map<String, FeatureSpec> SPECS = new LinkedHashMap<>();

    static {
        add("f.agents_90m", CASHOUT, ACCT, 90, ANY, DISTINCT, "agent_id", true);
        add("f.bills_20m", Set.of("BILL_PAY"), ACCT, 20, ANY, COUNT, null, false);
        add("f.card_30m", CARD_TXN, CARD, 30, ANY, COUNT, null, false);
        add("f.card_cnt_5m", CARD_TXN, CARD, 5, ANY, COUNT, null, false);
        add("f.card_count_10m", CARD_TXN, CARD, 10, ANY, COUNT, null, false);
        add("f.card_max_120m", CARD_TXN, CARD, 120, ANY, MAX, "amount", true);
        add("f.card_max_30m", CARD_TXN, CARD, 30, ANY, MAX, "amount", false);
        add("f.card_txn_15m", CARD_TXN, CARD, 15, ANY, COUNT, null, false);
        add("f.cash_count_60m", CASHOUT, CUST, 60, ANY, COUNT, null, false);
        add("f.cash_max_45m", CASHOUT, ACCT, 45, ANY, MAX, "amount", false);
        add("f.cashouts_10m", CASHOUT, ACCT, 10, ANY, COUNT, null, false);
        add("f.cp_senders_30m", TRANSFER, CP, 30, ANY, DISTINCT, "account_id", true);
        add("f.cust_amt_60m", Set.of("TRANSFER", "LOGIN"), CUST, 60, ANY, SUM, "amount", false);
        add("f.dev_big_60m", Set.of("TRANSFER", "MFS_CASHOUT"), DEV, 60, AMOUNT_GE_10000, COUNT, null, false);
        add("f.dev_fail_30m", LOGIN, DEV, 30, FAILED, COUNT, null, false);
        add("f.dev_people_60m", Set.of("LOGIN", "TRANSFER"), DEV, 60, ANY, DISTINCT, "customer.id", false);
        add("f.devices_60m", LOGIN, CUST, 60, ANY, DISTINCT, "device_id", false);
        add("f.failed_25m", LOGIN, CUST, 25, FAILED, COUNT, null, false);
        for (int n : new int[] {20, 30, 45, 60}) add("f.failed_logins_" + n + "m", LOGIN, CUST, n, FAILED, COUNT, null, false);
        add("f.last_memo", TRANSFER, ACCT, ALL, ANY, LAST, "memo", false);
        add("f.last_out_memo", Set.of("TRANSFER", "MFS_CASHOUT"), ACCT, ALL, ANY, LAST, "memo", false);
        add("f.last_reset_method", Set.of("PASSWORD_RESET"), CUST, ALL, ANY, LAST, "method", false);
        add("f.mins_since_device_change", Set.of("DEVICE_CHANGE"), CUST, ALL, ANY, MINS_SINCE, null, false);
        add("f.mins_since_fail", LOGIN, CUST, ALL, FAILED, MINS_SINCE, null, false);
        add("f.mins_since_login", LOGIN, CUST, ALL, SUCCEEDED, MINS_SINCE, null, false);
        add("f.mins_since_out", OUT4, ACCT, ALL, ANY, MINS_SINCE, null, false);
        add("f.mins_since_reset", Set.of("PASSWORD_RESET"), CUST, ALL, ANY, MINS_SINCE, null, false);
        add("f.mins_since_sim_swap", Set.of("SIM_SWAP"), CUST, ALL, ANY, MINS_SINCE, null, false);
        add("f.new_device", Set.of("DEVICE_CHANGE"), CUST, ALL, ANY, LAST, "new_device_id", false);
        add("f.out_cnt_60m", OUT4, ACCT, 60, ANY, COUNT, null, false);
        for (int n : new int[] {10, 15, 20, 25, 30}) add("f.out_count_" + n + "m", OUT4, ACCT, n, ANY, COUNT, null, false);
        add("f.out_new_sum_90m", TRANSFER, ACCT, 90, FIRST_SEEN_MISSING, SUM, "amount", false);
        add("f.out_sum_30m_inc", OUT4, ACCT, 30, ANY, SUM, "amount", true);
        for (int n : new int[] {15, 30, 60, 90}) add("f.out_sum_" + n + "m", OUT4, ACCT, n, ANY, SUM, "amount", false);
        add("f.payers_60m", TRANSFER, CP, 60, ANY, DISTINCT, "account_id", false);
        add("f.senders_15m", TRANSFER, CP, 15, ANY, DISTINCT, "account_id", true);
        add("f.senders_to_cp_60m", TRANSFER, CP, 60, ANY, DISTINCT, "account_id", true);
        add("f.small_card_10m", CARD_TXN, CARD, 10, AMOUNT_LE_100, COUNT, null, false);
        add("f.tr_max_60m", TRANSFER, ACCT, 60, ANY, MAX, "amount", false);
    }

    private FeatureCatalog() {}

    private static void add(String name, Set<String> types, String key, int window, Predicate<ObjectNode> filter,
                            Agg agg, String field, boolean currentCounts) {
        SPECS.put(name, new FeatureSpec(name, types, key, window, filter, agg, field, currentCounts));
    }

    public static FeatureSpec get(String name) {
        return SPECS.get(name);
    }

    public static boolean has(String name) {
        return SPECS.containsKey(name);
    }

    public static Set<String> names() {
        return SPECS.keySet();
    }

    private static boolean isBool(ObjectNode e, String field, boolean expected) {
        JsonNode v = Values.path(e, field);
        return v != null && v.isBoolean() && v.booleanValue() == expected;
    }

    /** compare(amount, x); Integer.MIN_VALUE if the event has no integral amount. */
    private static int amountCmp(ObjectNode e, long x) {
        JsonNode v = Values.path(e, "amount");
        if (v == null || !v.isIntegralNumber()) return Integer.MIN_VALUE;
        return v.bigIntegerValue().compareTo(BigInteger.valueOf(x));
    }
}
