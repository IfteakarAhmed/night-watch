package com.nightwatch.order;

import static com.nightwatch.TestEvents.*;
import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.nightwatch.pipeline.EventGateway;
import com.nightwatch.pipeline.Response;
import com.nightwatch.validate.Json;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class SequencerTest {
    EventGateway gw;

    @BeforeEach
    void setUp() {
        gw = gateway();
    }

    Response send(ObjectNode e) {
        return gw.handle(Json.write(e));
    }

    CompletableFuture<Response> async(ObjectNode e) {
        return CompletableFuture.supplyAsync(() -> send(e));
    }

    static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            throw new RuntimeException(e);
        }
    }

    @Test
    void outOfOrderWave4Then3() throws Exception {
        assertEquals(Response.ack(), send(start("S", 1500)));
        assertEquals(Response.ack(), send(login("S", 2)));
        long t0 = System.nanoTime();
        CompletableFuture<Response> f4 = async(transfer("S", 4));
        sleep(50);
        assertFalse(f4.isDone(), "seq 4 must wait for seq 3");
        CompletableFuture<Response> f3 = async(login("S", 3));
        assertEquals(Response.ack(), f3.get(2, TimeUnit.SECONDS));
        assertEquals(200, f4.get(2, TimeUnit.SECONDS).status());
        assertTrue(f4.get().body().contains("APPROVE"));
        assertTrue(System.nanoTime() - t0 < 1_000_000_000L, "no gap timeout should have fired");
    }

    @Test
    void duplicateReturnsIdenticalResponseEvenWithNewReceivedAt() {
        send(start("S", 1500));
        Response first = send(transfer("S", 2));
        ObjectNode dup = transfer("S", 2);
        dup.put("received_at", "2026-12-10T23:59:59+06:00");
        assertEquals(first, send(dup));
        assertEquals(Response.ack(), send(start("S", 1500)), "duplicate SESSION_START");
    }

    @Test
    void duplicateWhilePendingWaitsOnSameFuture() throws Exception {
        send(start("S", 1500));
        CompletableFuture<Response> a = async(transfer("S", 3));
        CompletableFuture<Response> b = async(transfer("S", 3));
        sleep(50);
        assertFalse(a.isDone() || b.isDone());
        assertEquals(Response.ack(), send(login("S", 2)));
        Response ra = a.get(2, TimeUnit.SECONDS);
        assertEquals(200, ra.status());
        assertEquals(ra, b.get(2, TimeUnit.SECONDS));
    }

    @Test
    void payloadMismatch() throws Exception {
        send(start("S", 1500));
        send(transfer("S", 2));
        ObjectNode other = transfer("S", 2);
        other.put("amount", 999);
        assertEquals(Response.error(409, "PAYLOAD_MISMATCH"), send(other));
        // mismatch against a pending seq
        CompletableFuture<Response> pending = async(transfer("S", 4));
        sleep(50);
        ObjectNode other4 = transfer("S", 4);
        other4.put("memo", "different");
        assertEquals(Response.error(409, "PAYLOAD_MISMATCH"), send(other4));
        // mismatch on SESSION_START
        ObjectNode s2 = start("S", 1500);
        ((ObjectNode) s2.get("config")).put("hold_capacity_per_hour", 9);
        assertEquals(Response.error(409, "PAYLOAD_MISMATCH"), send(s2));
        send(login("S", 3));
        assertEquals(200, pending.get(2, TimeUnit.SECONDS).status());
    }

    @Test
    void gapTimeoutGivesUpThenLateCopyIsStale() throws Exception {
        send(start("S", 200));
        long t0 = System.nanoTime();
        CompletableFuture<Response> f3 = async(login("S", 3));
        assertEquals(Response.ack(), f3.get(2, TimeUnit.SECONDS));
        long ms = (System.nanoTime() - t0) / 1_000_000;
        assertTrue(ms >= 180, "waited only " + ms + " ms");
        assertEquals(Response.error(409, "STALE_SEQ"), send(transfer("S", 2)));
        // next in line still works, and a done seq still answers as a duplicate
        assertEquals(Response.ack(), send(login("S", 4)));
        assertEquals(Response.ack(), send(login("S", 3)));
    }

    @Test
    void gapTimerRestartsForConsecutiveMissingSeqs() throws Exception {
        send(start("S", 150));
        CompletableFuture<Response> f4 = async(login("S", 4));
        assertEquals(Response.ack(), f4.get(2, TimeUnit.SECONDS)); // gave up 2, then 3
        assertEquals(Response.error(409, "STALE_SEQ"), send(login("S", 2)));
        assertEquals(Response.error(409, "STALE_SEQ"), send(login("S", 3)));
    }

    @Test
    void invalidEventDoesNotTakeItsTurn() {
        send(start("S", 1500));
        ObjectNode bad = transfer("S", 2);
        bad.put("amount", 0);
        assertEquals(Response.error(400, "INVALID_FIELD"), send(bad));
        assertEquals(200, send(transfer("S", 2)).status());
        ObjectNode bad3 = login("S", 3);
        bad3.remove("geo");
        assertEquals(400, send(bad3).status());
        assertEquals(Response.ack(), send(login("S", 3)));
    }

    @Test
    void sessionsAreIsolated() throws Exception {
        send(start("A", 1500));
        send(start("B", 1500));
        CompletableFuture<Response> a3 = async(login("A", 3)); // A is blocked on its seq 2
        sleep(30);
        assertEquals(Response.ack(), send(login("B", 2)));     // B is not
        assertEquals(Response.ack(), send(login("B", 3)));
        assertFalse(a3.isDone());
        assertEquals(Response.ack(), send(login("A", 2)));
        assertEquals(Response.ack(), a3.get(2, TimeUnit.SECONDS));
    }

    @Test
    void nonMoneyAndMoneyPlaceholder() {
        send(start("S", 1500));
        assertEquals(Response.ack(), send(beneficiaryAdd("S", 2)));
        assertEquals(Response.ack(), send(verdict("S", 3)));
        assertEquals(200, send(cardTxn("S", 4)).status());
        assertEquals(Response.ack(), send(sessionEnd("S", 5)));
    }
}
