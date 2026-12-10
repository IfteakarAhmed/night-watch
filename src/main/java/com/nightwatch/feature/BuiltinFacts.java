package com.nightwatch.feature;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.BooleanNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.nightwatch.ledger.Ledger;
import java.math.BigInteger;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/** Built-in facts (Rule Language §1.5 item 2). Money-out events only; counterparty.* on TRANSFER only. */
public final class BuiltinFacts {
    private static final JsonNodeFactory F = JsonNodeFactory.instance;

    public static final Set<String> NAMES = Set.of(
            "account.balance", "txn.hour", "txn.geo_is_home", "txn.amount_pct_of_monthly_avg",
            "counterparty.is_new", "counterparty.first_seen_days", "counterparty.confirmed_fraud",
            "counterparty.mins_since_beneficiary_add");

    static final Set<String> MONEY_OUT = Set.of("TRANSFER", "MFS_CASHOUT", "CARD_TXN", "BILL_PAY");

    private BuiltinFacts() {}

    public static Optional<JsonNode> get(String name, HistoryEvent cur, List<HistoryEvent> history, Ledger ledger) {
        if (!MONEY_OUT.contains(cur.type())) return Optional.empty();
        ObjectNode e = cur.event();
        boolean transfer = cur.type().equals("TRANSFER");
        return switch (name) {
            case "account.balance" -> Optional.of(F.numberNode(ledger.available(e.get("account_id").asText())));
            case "txn.hour" -> Optional.of(F.numberNode(Integer.parseInt(e.get("ts").asText().substring(11, 13))));
            case "txn.geo_is_home" -> geoIsHome(e);
            case "txn.amount_pct_of_monthly_avg" -> amountPct(e);
            case "counterparty.is_new" -> transfer
                    ? Optional.of(BooleanNode.valueOf(Values.path(e, "counterparty.first_seen") == null))
                    : Optional.empty();
            case "counterparty.first_seen_days" -> transfer ? firstSeenDays(e) : Optional.empty();
            case "counterparty.confirmed_fraud" -> transfer
                    ? Optional.of(BooleanNode.valueOf(ledger.isConfirmedFraud(e.get("counterparty").get("account_id").asText())))
                    : Optional.empty();
            case "counterparty.mins_since_beneficiary_add" -> transfer ? minsSinceBeneficiaryAdd(cur, history) : Optional.empty();
            default -> Optional.empty();
        };
    }

    private static Optional<JsonNode> geoIsHome(ObjectNode e) {
        JsonNode geo = Values.path(e, "geo");
        if (geo == null) return Optional.empty(); // only events that carry a geo
        JsonNode home = Values.path(e, "customer.home_geo");
        return Optional.of(BooleanNode.valueOf(home != null && Values.same(geo, home)));
    }

    private static Optional<JsonNode> amountPct(ObjectNode e) {
        JsonNode amount = Values.path(e, "amount");
        JsonNode avg = Values.path(e, "customer.avg_monthly_out");
        if (amount == null || avg == null || !amount.isIntegralNumber() || !avg.isIntegralNumber()) return Optional.empty();
        BigInteger divisor = avg.bigIntegerValue().max(BigInteger.ONE);
        BigInteger[] qr = amount.bigIntegerValue().multiply(BigInteger.valueOf(100)).divideAndRemainder(divisor);
        BigInteger q = qr[1].signum() < 0 ? qr[0].subtract(BigInteger.ONE) : qr[0]; // floor
        return Optional.of(F.numberNode(q));
    }

    private static Optional<JsonNode> firstSeenDays(ObjectNode e) {
        JsonNode fs = Values.path(e, "counterparty.first_seen");
        if (fs == null) return Optional.empty();
        LocalDate first = LocalDate.parse(fs.asText());
        LocalDate today = LocalDate.parse(e.get("ts").asText().substring(0, 10)); // ts is Dhaka time
        return Optional.of(F.numberNode(ChronoUnit.DAYS.between(first, today)));
    }

    private static Optional<JsonNode> minsSinceBeneficiaryAdd(HistoryEvent cur, List<HistoryEvent> history) {
        JsonNode cust = Values.path(cur.event(), "customer.id");
        JsonNode payee = Values.path(cur.event(), "counterparty.account_id");
        if (cust == null || payee == null) return Optional.empty();
        for (int i = history.size() - 1; i >= 0; i--) {
            HistoryEvent h = history.get(i);
            if (h.type().equals("BENEFICIARY_ADD")
                    && Values.same(Values.path(h.event(), "customer.id"), cust)
                    && Values.same(Values.path(h.event(), "beneficiary.account_id"), payee)) {
                return Optional.of(F.numberNode(Math.floorDiv(cur.epochSec() - h.epochSec(), 60)));
            }
        }
        return Optional.empty();
    }
}
