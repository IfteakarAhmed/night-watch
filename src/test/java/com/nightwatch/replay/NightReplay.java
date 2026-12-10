package com.nightwatch.replay;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.nightwatch.pipeline.EventGateway;
import com.nightwatch.pipeline.Response;
import com.nightwatch.validate.Json;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * Replays a night file: "seq" deliveries one by one; a run of "ooo" deliveries is sent concurrently in the
 * wave's order with a 50 ms stagger. Returns one line per mismatch (status or body, "explanation" ignored).
 */
public final class NightReplay {
    private NightReplay() {}

    public static List<String> run(EventGateway gw, Path nightFile) throws Exception {
        JsonNode night = Json.MAPPER.readTree(Files.readString(nightFile));
        JsonNode deliveries = night.get("deliveries");
        List<String> problems = new ArrayList<>();
        int wave = 0;
        int i = 0;
        while (i < deliveries.size()) {
            JsonNode d = deliveries.get(i);
            if (!"ooo".equals(d.path("wave").asText())) {
                check(problems, d, gw.handle(Json.write(d.get("event"))));
                i++;
                continue;
            }
            Map<Long, Deque<JsonNode>> bySeq = new HashMap<>();
            while (i < deliveries.size() && "ooo".equals(deliveries.get(i).path("wave").asText())) {
                JsonNode x = deliveries.get(i++);
                bySeq.computeIfAbsent(x.get("event").get("seq").asLong(), k -> new ArrayDeque<>()).add(x);
            }
            JsonNode order = night.get("waves").get(wave++).get("order");
            List<JsonNode> sent = new ArrayList<>();
            List<CompletableFuture<Response>> futures = new ArrayList<>();
            try (ExecutorService ex = Executors.newVirtualThreadPerTaskExecutor()) {
                for (JsonNode s : order) {
                    JsonNode x = bySeq.get(s.asLong()).poll();
                    String body = Json.write(x.get("event"));
                    sent.add(x);
                    futures.add(CompletableFuture.supplyAsync(() -> gw.handle(body), ex));
                    Thread.sleep(50);
                }
                for (int k = 0; k < sent.size(); k++) check(problems, sent.get(k), futures.get(k).get(8, TimeUnit.SECONDS));
            }
        }
        return problems;
    }

    private static void check(List<String> problems, JsonNode d, Response r) {
        String where = "seq " + d.get("event").get("seq") + " " + d.get("event").get("type").asText();
        if (d.get("status").asInt() != r.status()) {
            problems.add(where + ": status " + r.status() + " expected " + d.get("status") + " body " + r.body());
            return;
        }
        ObjectNode expected = (ObjectNode) Json.parseObject(Json.write(d.get("body")));
        ObjectNode actual = Json.parseObject(r.body());
        expected.remove("explanation");
        actual.remove("explanation");
        if (!expected.equals(actual)) problems.add(where + ":\n  got      " + actual + "\n  expected " + expected);
    }
}
