package com.nightwatch.session;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.nightwatch.feature.HistoryEvent;
import com.nightwatch.ledger.Ledger;
import com.nightwatch.pipeline.Response;
import com.nightwatch.rule.model.CompiledRuleset;
import java.util.HashMap;
import java.util.HashSet;
import java.util.ArrayList;
import java.util.List;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.locks.ReentrantLock;

/** All state of one night. Every field below the lock is guarded by {@link #lock}. */
public final class Session {
    /** A valid event waiting for its turn. payload = event without received_at. */
    public record Pending(ObjectNode payload, ObjectNode event, String type, CompletableFuture<Response> future,
                          long deadlineNanos) {}

    /** A processed event and the answer it got. */
    public record Stored(ObjectNode payload, Response response) {}

    public final String id;
    public final JsonNode config;
    public final Set<String> accountIds;
    public final long gapTimeoutMs;

    public final ReentrantLock lock = new ReentrantLock();
    public long nextSeq;
    public final Map<Long, Pending> pending = new HashMap<>();
    public final Map<Long, Stored> done = new HashMap<>();
    public final Set<Long> givenUp = new HashSet<>();
    public ScheduledFuture<?> gapTimer;
    public long gapTimerSeq = -1;

    public final Ledger ledger;
    /** Every valid, non-duplicate event already processed, in seq order, whatever decision it got. */
    public final List<HistoryEvent> history = new ArrayList<>();
    /** Best ruleset available now; replaced when a newer compile finishes (even late). */
    public volatile CompiledRuleset liveRules = CompiledRuleset.defaultOnly("", com.nightwatch.rule.model.Decision.APPROVE, "NONE");
    /** Completes when the latest ruleset compile has finished (successfully or not). */
    public volatile CompletableFuture<Void> compiling;
    public final Object rulesLock = new Object();
    public long compileGen;   // pipeline, under the session lock
    public long gaveUpGen;    // pipeline, under the session lock: a request already waited this long for this compile
    public long appliedGen;   // guarded by rulesLock

    /** Created from a validated SESSION_START; it is itself the first event to be sequenced. */
    public Session(ObjectNode sessionStart) {
        this.id = sessionStart.get("session_id").asText();
        this.config = sessionStart.get("config");
        Set<String> ids = new LinkedHashSet<>();
        for (JsonNode a : config.get("accounts")) ids.add(a.get("account_id").asText());
        this.accountIds = Set.copyOf(ids);
        this.gapTimeoutMs = config.get("gap_timeout_ms").asLong();
        this.nextSeq = sessionStart.get("seq").asLong();
        this.ledger = new Ledger(config);
    }
}
