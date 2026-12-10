package com.nightwatch.order;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.nightwatch.pipeline.EventProcessor;
import com.nightwatch.pipeline.Response;
import com.nightwatch.session.Session;
import com.nightwatch.session.Session.Pending;
import com.nightwatch.session.Session.Stored;
import com.nightwatch.validate.EventValidator;
import com.nightwatch.validate.Json;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Spec §6: processes each session's events strictly in seq order, answers duplicates from the
 * stored response, and gives up on a missing seq after gap_timeout_ms.
 */
public class Sequencer {
    /** Total time budget of one request, from arrival (spec limit is 8 s). */
    public static final long REQUEST_BUDGET_MS = 7000;
    /** A request waits for its own future at most this long from arrival. */
    static final long WAIT_MS = 7500;

    private static final ScheduledExecutorService TIMERS = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "gap-timer");
        t.setDaemon(true);
        return t;
    });

    private final EventProcessor processor;

    public Sequencer(EventProcessor processor) {
        this.processor = processor;
    }

    /** Submits a fully validated event and waits for its answer. */
    public Response submit(Session s, ObjectNode event, String type, long arrivedNanos) {
        long seq = event.get("seq").asLong();
        ObjectNode payload = Json.withoutReceivedAt(event);
        CompletableFuture<Response> future;
        s.lock.lock();
        try {
            Stored stored = s.done.get(seq);
            if (stored != null) {
                return stored.payload().equals(payload) ? stored.response() : Response.error(409, "PAYLOAD_MISMATCH");
            }
            Pending p = s.pending.get(seq);
            if (p != null) {
                if (!p.payload().equals(payload)) return Response.error(409, "PAYLOAD_MISMATCH");
                future = p.future();
            } else if (s.givenUp.contains(seq) || seq < s.nextSeq) {
                return Response.error(409, "STALE_SEQ");
            } else {
                future = new CompletableFuture<>();
                s.pending.put(seq, new Pending(payload, event, type, future,
                        arrivedNanos + TimeUnit.MILLISECONDS.toNanos(REQUEST_BUDGET_MS)));
                drain(s);
            }
        } finally {
            s.lock.unlock();
        }
        return await(future, type, arrivedNanos);
    }

    private Response await(CompletableFuture<Response> f, String type, long arrivedNanos) {
        try {
            long left = TimeUnit.MILLISECONDS.toNanos(WAIT_MS) - (System.nanoTime() - arrivedNanos);
            return f.get(Math.max(1, left), TimeUnit.NANOSECONDS);
        } catch (Exception e) {
            return fallback(type);
        }
    }

    /** Lock held. Processes every consecutive ready event, then re-arms the gap timer. */
    private void drain(Session s) {
        Pending p;
        while ((p = s.pending.remove(s.nextSeq)) != null) {
            Response r;
            try {
                r = processor.process(s, p.event(), p.type(), p.deadlineNanos());
            } catch (Throwable t) {
                r = fallback(p.type());
            }
            s.done.put(s.nextSeq, new Stored(p.payload(), r));
            s.nextSeq++;
            p.future().complete(r);
        }
        updateTimer(s);
    }

    /** Lock held. A gap exists when events wait but nextSeq has not arrived. */
    private void updateTimer(Session s) {
        if (s.pending.isEmpty()) {
            cancelTimer(s);
            return;
        }
        if (s.gapTimer != null && s.gapTimerSeq == s.nextSeq) return; // already timing this gap
        cancelTimer(s);
        long waitingFor = s.nextSeq;
        s.gapTimerSeq = waitingFor;
        s.gapTimer = TIMERS.schedule(() -> Thread.startVirtualThread(() -> giveUp(s, waitingFor)),
                s.gapTimeoutMs, TimeUnit.MILLISECONDS);
    }

    private void cancelTimer(Session s) {
        if (s.gapTimer != null) s.gapTimer.cancel(false);
        s.gapTimer = null;
        s.gapTimerSeq = -1;
    }

    private void giveUp(Session s, long waitingFor) {
        s.lock.lock();
        try {
            if (s.gapTimerSeq != waitingFor || s.nextSeq != waitingFor || s.pending.containsKey(waitingFor)) return;
            s.gapTimer = null;
            s.gapTimerSeq = -1;
            s.givenUp.add(waitingFor);
            s.nextSeq++;
            drain(s);
        } finally {
            s.lock.unlock();
        }
    }

    /** Used only if processing crashed or timed out: never a 5xx. */
    static Response fallback(String type) {
        if (!EventValidator.isMoney(type)) return Response.ack();
        String decision = "APPROVE";
        return new Response(200, "{\"decision\":\"" + decision + "\",\"reason_codes\":[\"NONE\"],"
                + "\"matched_rules\":[],\"actions\":[],\"facts\":{},\"explanation\":\"internal fallback\"}");
    }
}
