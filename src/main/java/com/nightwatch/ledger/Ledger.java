package com.nightwatch.ledger;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * Money state of one night (spec §10). "available" already excludes reserved holds.
 * Not thread-safe: only touched under the session lock.
 */
public final class Ledger {
    /** An open HOLD: amount reserved from account; receiver is the A- account of an INTERNAL transfer, else null. */
    public record Hold(long seq, String account, long amount, String receiver) {}

    public enum VerdictEffect { RELEASED, CAPTURED, NONE }

    private final Map<String, Long> available = new HashMap<>();
    private final Set<String> frozen = new HashSet<>();
    private final Map<String, Integer> holdsUsedPerHour = new HashMap<>();
    private final Map<Long, Hold> openHolds = new HashMap<>();
    private final Set<String> confirmedFraudPayees = new HashSet<>();
    private final long holdCapacityPerHour;

    public Ledger(JsonNode config) {
        for (JsonNode a : config.get("accounts")) {
            available.put(a.get("account_id").asText(), a.get("balance").asLong());
        }
        this.holdCapacityPerHour = config.get("hold_capacity_per_hour").asLong();
    }

    public long available(String account) {
        return available.getOrDefault(account, 0L);
    }

    public void credit(String account, long amount) {
        available.merge(account, amount, Long::sum);
    }

    public void debit(String account, long amount) {
        available.merge(account, -amount, Long::sum);
    }

    public boolean isFrozen(String account) {
        return frozen.contains(account);
    }

    public void freeze(String account) {
        frozen.add(account);
    }

    /** Hour bucket = "YYYY-MM-DDTHH" of the event ts (already Dhaka time). */
    public static String hourBucket(String ts) {
        return ts.substring(0, 13);
    }

    public boolean holdCapacityLeft(String hourBucket) {
        return holdsUsedPerHour.getOrDefault(hourBucket, 0) < holdCapacityPerHour;
    }

    /** A final HOLD: reserve the amount and use one unit of this hour's capacity (never returned). */
    public void hold(Hold h, String hourBucket) {
        debit(h.account(), h.amount());
        holdsUsedPerHour.merge(hourBucket, 1, Integer::sum);
        openHolds.put(h.seq(), h);
    }

    /** FRAUD releases an open hold, LEGIT captures it (crediting an INTERNAL receiver). Otherwise nothing. */
    public VerdictEffect resolveHold(long refSeq, boolean fraud) {
        Hold h = openHolds.remove(refSeq);
        if (h == null) return VerdictEffect.NONE;
        if (fraud) {
            credit(h.account(), h.amount());
            return VerdictEffect.RELEASED;
        }
        if (h.receiver() != null) credit(h.receiver(), h.amount());
        return VerdictEffect.CAPTURED;
    }

    public void confirmFraudPayee(String payeeAccount) {
        confirmedFraudPayees.add(payeeAccount);
    }

    public boolean isConfirmedFraud(String payeeAccount) {
        return confirmedFraudPayees.contains(payeeAccount);
    }
}
