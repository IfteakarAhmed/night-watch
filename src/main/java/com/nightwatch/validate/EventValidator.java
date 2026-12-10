package com.nightwatch.validate;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.math.BigInteger;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.ResolverStyle;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Spec §7 / §8.4 validation. Callers run the steps in this order:
 * parse -> envelope -> (UNKNOWN_TYPE inside envelope) -> UNKNOWN_SESSION (caller) -> typeFields -> accounts.
 */
public final class EventValidator {
    public static final String MISSING = "MISSING_FIELD";
    public static final String INVALID = "INVALID_FIELD";

    public static final Set<String> MONEY_IN = Set.of("SALARY_CREDIT", "REMITTANCE_IN");
    public static final Set<String> MONEY_OUT = Set.of("TRANSFER", "MFS_CASHOUT", "CARD_TXN", "BILL_PAY");

    static final Set<String> RAILS = Set.of("NPSB", "BEFTN", "RTGS", "INTERNAL");
    static final Set<String> ENTRY_MODES = Set.of("ONLINE", "POS");
    static final Set<String> VERDICTS = Set.of("FRAUD", "LEGIT");
    static final Set<String> SEGMENTS = Set.of("STUDENT", "SALARIED", "BUSINESS", "ELDERLY", "EXPAT_FAMILY", "GENERAL");
    static final Set<String> AGE_BANDS = Set.of("18-25", "26-35", "36-45", "46-59", "60+");

    private static final Pattern TS = Pattern.compile("^\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}\\+06:00$");
    private static final Pattern DATE = Pattern.compile("^\\d{4}-\\d{2}-\\d{2}$");
    private static final DateTimeFormatter TS_FMT =
            DateTimeFormatter.ofPattern("uuuu-MM-dd'T'HH:mm:ss").withResolverStyle(ResolverStyle.STRICT);
    private static final DateTimeFormatter DATE_FMT =
            DateTimeFormatter.ofPattern("uuuu-MM-dd").withResolverStyle(ResolverStyle.STRICT);

    /** Kinds of required fields (spec §7.3/§7.4). */
    enum Kind { STR, AMOUNT, INT, BOOL, RAIL, ENTRY_MODE, VERDICT, CUSTOMER, COUNTERPARTY, BENEFICIARY, MERCHANT, CONFIG, RULES }

    /** Required fields per type, in table order (spec §7.3). memo is handled separately (optional). */
    static final Map<String, Map<String, Kind>> FIELDS = new LinkedHashMap<>();

    static {
        type("ANALYST_VERDICT", "ref_seq", Kind.INT, "verdict", Kind.VERDICT);
        type("BENEFICIARY_ADD", "customer", Kind.CUSTOMER, "beneficiary", Kind.BENEFICIARY);
        type("BILL_PAY", "customer", Kind.CUSTOMER, "account_id", Kind.STR, "amount", Kind.AMOUNT,
                "biller_category", Kind.STR);
        type("CARD_TXN", "customer", Kind.CUSTOMER, "account_id", Kind.STR, "amount", Kind.AMOUNT,
                "card_id", Kind.STR, "merchant", Kind.MERCHANT, "entry_mode", Kind.ENTRY_MODE);
        type("DEVICE_CHANGE", "customer", Kind.CUSTOMER, "old_device_id", Kind.STR, "new_device_id", Kind.STR);
        type("LOGIN", "customer", Kind.CUSTOMER, "device_id", Kind.STR, "geo", Kind.STR, "success", Kind.BOOL);
        type("MFS_CASHOUT", "customer", Kind.CUSTOMER, "account_id", Kind.STR, "amount", Kind.AMOUNT,
                "agent_id", Kind.STR, "geo", Kind.STR);
        type("PASSWORD_RESET", "customer", Kind.CUSTOMER, "device_id", Kind.STR, "method", Kind.STR);
        type("REMITTANCE_IN", "customer", Kind.CUSTOMER, "account_id", Kind.STR, "amount", Kind.AMOUNT,
                "source_country", Kind.STR);
        type("RULES_UPDATE", "rules", Kind.RULES);
        type("SALARY_CREDIT", "customer", Kind.CUSTOMER, "account_id", Kind.STR, "amount", Kind.AMOUNT,
                "source", Kind.STR);
        type("SESSION_END");
        type("SESSION_START", "config", Kind.CONFIG);
        type("SIM_SWAP", "customer", Kind.CUSTOMER);
        type("TRANSFER", "customer", Kind.CUSTOMER, "account_id", Kind.STR, "amount", Kind.AMOUNT,
                "rail", Kind.RAIL, "device_id", Kind.STR, "geo", Kind.STR, "counterparty", Kind.COUNTERPARTY);
    }

    private static void type(String name, Object... pairs) {
        Map<String, Kind> m = new LinkedHashMap<>();
        for (int i = 0; i < pairs.length; i += 2) m.put((String) pairs[i], (Kind) pairs[i + 1]);
        FIELDS.put(name, m);
    }

    private EventValidator() {}

    public static boolean isMoney(String type) {
        return MONEY_IN.contains(type) || MONEY_OUT.contains(type);
    }

    /** Envelope checks, then UNKNOWN_TYPE. Returns the type. */
    public static String envelope(ObjectNode e) {
        str(req(e, "session_id"));
        JsonNode seq = req(e, "seq");
        if (!seq.isIntegralNumber() || seq.bigIntegerValue().signum() <= 0
                || seq.bigIntegerValue().bitLength() > 62) throw bad(INVALID);
        JsonNode type = req(e, "type");
        str(type);
        timestamp(req(e, "ts"));
        timestamp(req(e, "received_at"));
        if (!FIELDS.containsKey(type.asText())) throw bad("UNKNOWN_TYPE");
        return type.asText();
    }

    /** Required fields of the type (spec §7.3–7.7). */
    public static void typeFields(ObjectNode e, String type) {
        for (Map.Entry<String, Kind> f : FIELDS.get(type).entrySet()) check(req(e, f.getKey()), f.getValue());
        if (type.equals("TRANSFER") || type.equals("MFS_CASHOUT")) {
            JsonNode memo = e.get("memo");
            if (memo != null && !memo.isNull() && !memo.isTextual()) throw bad(INVALID);
        }
    }

    /** UNKNOWN_ACCOUNT: money event account, or INTERNAL transfer's counterparty account. */
    public static void accounts(ObjectNode e, String type, Set<String> accountIds) {
        if (!isMoney(type)) return;
        if (!accountIds.contains(e.get("account_id").asText())) throw bad("UNKNOWN_ACCOUNT");
        if (type.equals("TRANSFER") && e.get("rail").asText().equals("INTERNAL")
                && !accountIds.contains(e.get("counterparty").get("account_id").asText())) {
            throw bad("UNKNOWN_ACCOUNT");
        }
    }

    private static void check(JsonNode v, Kind k) {
        switch (k) {
            case STR -> str(v);
            case AMOUNT -> positive(v);
            case INT -> integer(v);
            case BOOL -> { if (!v.isBoolean()) throw bad(INVALID); }
            case RAIL -> oneOf(v, RAILS);
            case ENTRY_MODE -> oneOf(v, ENTRY_MODES);
            case VERDICT -> oneOf(v, VERDICTS);
            case CUSTOMER -> customer(v);
            case COUNTERPARTY -> counterparty(v);
            case BENEFICIARY -> { obj(v); str(req(v, "account_id")); str(req(v, "bank")); str(req(v, "name")); }
            case MERCHANT -> { obj(v); str(req(v, "id")); str(req(v, "category")); str(req(v, "country")); }
            case CONFIG -> config(v);
            case RULES -> obj(v);
        }
    }

    private static void customer(JsonNode c) {
        obj(c);
        str(req(c, "id"));
        oneOf(req(c, "segment"), SEGMENTS);
        oneOf(req(c, "age_band"), AGE_BANDS);
        nonNegative(req(c, "account_age_days"));
        nonNegative(req(c, "last_active_days"));
        nonNegative(req(c, "avg_monthly_out"));
        str(req(c, "home_geo"));
    }

    private static void counterparty(JsonNode c) {
        obj(c);
        str(req(c, "account_id"));
        str(req(c, "bank"));
        str(req(c, "name"));
        // first_seen: the KEY is required; its value is null or a valid YYYY-MM-DD date.
        if (!c.has("first_seen")) throw bad(MISSING);
        JsonNode fs = c.get("first_seen");
        if (!fs.isNull()) date(fs);
    }

    private static void config(JsonNode c) {
        obj(c);
        timestamp(req(c, "night_start"));
        timestamp(req(c, "night_end"));
        nonNegative(req(c, "hold_capacity_per_hour"));
        nonNegative(req(c, "gap_timeout_ms"));
        JsonNode accounts = req(c, "accounts");
        if (!accounts.isArray()) throw bad(INVALID);
        for (JsonNode a : accounts) {
            obj(a);
            str(req(a, "account_id"));
            str(req(a, "customer_id"));
            nonNegative(req(a, "balance"));
        }
        obj(req(c, "rules"));
    }

    // ---- primitives ----

    private static JsonNode req(JsonNode o, String field) {
        JsonNode v = o.get(field);
        if (v == null || v.isNull()) throw bad(MISSING);
        return v;
    }

    private static void obj(JsonNode v) { if (!v.isObject()) throw bad(INVALID); }

    private static void str(JsonNode v) { if (!v.isTextual()) throw bad(INVALID); }

    private static void integer(JsonNode v) { if (!v.isIntegralNumber()) throw bad(INVALID); }

    private static void nonNegative(JsonNode v) {
        integer(v);
        if (v.bigIntegerValue().signum() < 0) throw bad(INVALID);
    }

    private static void positive(JsonNode v) {
        integer(v);
        if (v.bigIntegerValue().compareTo(BigInteger.ZERO) <= 0) throw bad(INVALID);
    }

    private static void oneOf(JsonNode v, Set<String> allowed) {
        if (!v.isTextual() || !allowed.contains(v.asText())) throw bad(INVALID);
    }

    private static void timestamp(JsonNode v) {
        if (!v.isTextual() || !TS.matcher(v.asText()).matches()) throw bad(INVALID);
        try {
            LocalDateTime.parse(v.asText().substring(0, 19), TS_FMT);
        } catch (Exception ex) {
            throw bad(INVALID);
        }
    }

    private static void date(JsonNode v) {
        if (!v.isTextual() || !DATE.matcher(v.asText()).matches()) throw bad(INVALID);
        try {
            LocalDate.parse(v.asText(), DATE_FMT);
        } catch (Exception ex) {
            throw bad(INVALID);
        }
    }

    private static ValidationException bad(String code) {
        return ValidationException.bad(code);
    }
}
