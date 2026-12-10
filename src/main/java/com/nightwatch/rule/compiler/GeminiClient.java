package com.nightwatch.rule.compiler;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Google Gemini generateContent (fallback provider), JSON output at temperature 0.
 *
 * <p>Model failover: the client keeps a ranked list of models. A model that answers 429/5xx/overloaded/
 * UNAVAILABLE (or times out, or is not found) cools down for 60 s and the next ranked model is tried at once,
 * within the same call deadline. Only after 3 different models fail in a row is the whole provider marked
 * unavailable (for 60 s), so the compiler moves on to the next provider.
 *
 * <p>Ranking (GEMINI_MODEL not set): a background job lists the flash models and sends each a tiny probe at
 * startup and every 30 minutes (never per compile). Models that answered 200 come first, fastest first; the
 * others follow, newest first. GEMINI_MODEL pins a single model.
 */
final class GeminiClient implements LlmClient {
    private static final Logger log = LoggerFactory.getLogger(GeminiClient.class);
    static final Duration COOL_DOWN = Duration.ofSeconds(60);
    static final int FAILED_MODELS_BEFORE_DOWN = 3;
    private static final Duration REPROBE = Duration.ofMinutes(30);
    private static final ScheduledExecutorService SCHEDULER = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "gemini-probe");
        t.setDaemon(true);
        return t;
    });

    /** One generateContent request to one model; throws {@link Http.StatusException} on non-2xx. */
    interface Transport {
        JsonNode post(String model, JsonNode body, Duration timeout) throws Exception;
    }

    private final boolean hasKey;
    private final Transport transport;
    private volatile List<String> ranking;
    private final CompletableFuture<Void> firstRanking = new CompletableFuture<>();
    private final Map<String, Long> coolUntil = new ConcurrentHashMap<>();
    private final Set<String> failedInARow = new LinkedHashSet<>();
    private final Set<String> noThinking = ConcurrentHashMap.newKeySet();
    private volatile long downUntil = System.nanoTime();

    /** model null: ranked by background probes; otherwise only that model is used. */
    GeminiClient(String key, String model) {
        this.hasKey = key != null;
        this.transport = (m, body, timeout) -> Http.postJson(
                "https://generativelanguage.googleapis.com/v1beta/models/" + m + ":generateContent",
                Map.of("x-goog-api-key", key), body, timeout);
        if (key == null || model != null) {
            ranking = model == null ? List.of() : List.of(model);
            firstRanking.complete(null);
        } else {
            ranking = List.of();
            SCHEDULER.scheduleWithFixedDelay(() -> reprobe(key), 0, REPROBE.toMinutes(), TimeUnit.MINUTES);
        }
    }

    /** For tests: a fixed ranking over a fake transport. */
    GeminiClient(Transport transport, List<String> ranking) {
        this.hasKey = true;
        this.transport = transport;
        this.ranking = List.copyOf(ranking);
        firstRanking.complete(null);
    }

    /** The current ranking, waiting at most {@code wait} for the first probe round. */
    List<String> ranking(Duration wait) {
        try {
            firstRanking.get(wait.toMillis(), TimeUnit.MILLISECONDS);
        } catch (Exception ignored) {
            // not probed yet: use what we have
        }
        return ranking;
    }

    boolean cooling(String model) {
        Long until = coolUntil.get(model);
        return until != null && until - System.nanoTime() > 0;
    }

    @Override
    public String name() {
        List<String> r = ranking;
        return "gemini:" + (r.isEmpty() ? "auto" : r.get(0));
    }

    @Override
    public boolean available() {
        return hasKey && System.nanoTime() - downUntil >= 0;
    }

    @Override
    public Reply complete(String system, List<Message> messages, Duration timeout) throws Exception {
        long t0 = System.nanoTime();
        long deadline = t0 + timeout.toNanos();
        Exception last = null;
        for (String m : ranking(Duration.ofMillis(Math.min(2000, timeout.toMillis() / 2)))) {
            if (cooling(m)) continue;
            long left = deadline - System.nanoTime();
            if (left < 500_000_000L) break;
            try {
                Reply r = call(m, system, messages, Duration.ofNanos(left), t0);
                synchronized (failedInARow) {
                    failedInARow.clear();
                }
                return r;
            } catch (Exception e) {
                if (!modelTrouble(e)) throw e; // e.g. 400: the compiler decides (retry / next provider)
                last = e;
                coolUntil.put(m, System.nanoTime() + COOL_DOWN.toNanos());
                log.warn("Gemini model {} cooling for {} s: {}", m, COOL_DOWN.toSeconds(), e.toString());
                synchronized (failedInARow) {
                    failedInARow.add(m);
                    if (failedInARow.size() >= FAILED_MODELS_BEFORE_DOWN) {
                        failedInARow.clear();
                        downUntil = System.nanoTime() + COOL_DOWN.toNanos();
                        throw new IOException("Gemini unavailable: " + FAILED_MODELS_BEFORE_DOWN
                                + " different models failed in a row", e);
                    }
                }
            }
        }
        throw last != null ? last : new IOException("no Gemini model available (all cooling or none ranked)");
    }

    /** Errors that are about this model right now, not about the request. */
    static boolean modelTrouble(Exception e) {
        if (e instanceof HttpTimeoutException) return true;
        if (!(e instanceof Http.StatusException s)) return false;
        return s.status == 429 || s.status == 404 || s.status >= 500
                || s.body.contains("UNAVAILABLE") || s.body.contains("RESOURCE_EXHAUSTED")
                || s.body.toLowerCase(java.util.Locale.ROOT).contains("overloaded");
    }

    private Reply call(String model, String system, List<Message> messages, Duration timeout, long t0) throws Exception {
        ObjectNode b = Http.MAPPER.createObjectNode();
        b.putObject("systemInstruction").putArray("parts").addObject().put("text", system);
        ArrayNode contents = b.putArray("contents");
        for (Message m : messages) {
            ObjectNode c = contents.addObject();
            c.put("role", m.role().equals("assistant") ? "model" : "user");
            c.putArray("parts").addObject().put("text", m.text());
        }
        ObjectNode gen = b.putObject("generationConfig");
        gen.put("temperature", 0);
        gen.put("maxOutputTokens", 8192);
        gen.put("responseMimeType", "application/json");
        boolean thinking = !noThinking.contains(model) && setThinking(gen, model);
        JsonNode resp;
        try {
            resp = transport.post(model, b, timeout);
        } catch (Http.StatusException e) {
            if (!thinking || e.status != 400 || !e.body.contains("hinking")) throw e;
            noThinking.add(model); // this model rejects our thinking setting: send without it
            gen.remove("thinkingConfig");
            resp = transport.post(model, b, timeout);
        }
        StringBuilder text = new StringBuilder();
        for (JsonNode part : resp.path("candidates").path(0).path("content").path("parts")) {
            if (!part.path("thought").asBoolean(false)) text.append(part.path("text").asText(""));
        }
        JsonNode u = resp.path("usageMetadata");
        return new Reply(text.toString(), 0, u.path("promptTokenCount").asLong(), u.path("candidatesTokenCount").asLong(),
                u.path("cachedContentTokenCount").asLong(), 0, (System.nanoTime() - t0) / 1_000_000);
    }

    /** Keep thinking short: the default thinking of 2.5/3.x flash takes longer than the call budget. */
    private static boolean setThinking(ObjectNode gen, String model) {
        if (model.contains("2.5-flash")) gen.putObject("thinkingConfig").put("thinkingBudget", 0);
        else if (model.startsWith("gemini-3")) gen.putObject("thinkingConfig").put("thinkingLevel", "low");
        else return false;
        return true;
    }

    // ---------- background ranking ----------

    record Probe(String model, int status, long ms) {}

    private void reprobe(String key) {
        try {
            List<String> candidates = ModelDiscovery.geminiCandidates(key);
            var exec = Executors.newVirtualThreadPerTaskExecutor();
            List<CompletableFuture<Probe>> futures = new ArrayList<>();
            for (String m : candidates) futures.add(CompletableFuture.supplyAsync(() -> probe(m), exec));
            List<Probe> probes = futures.stream().map(CompletableFuture::join).toList();
            ranking = rank(probes);
            log.info("Gemini ranking {} from probes {}", ranking, probes);
        } catch (Exception e) {
            log.warn("Gemini probe round failed: {}", e.toString());
        } finally {
            firstRanking.complete(null);
        }
    }

    private Probe probe(String model) {
        ObjectNode b = Http.MAPPER.createObjectNode();
        b.putArray("contents").addObject().put("role", "user").putArray("parts").addObject().put("text", "Reply with: ok");
        ObjectNode gen = b.putObject("generationConfig");
        gen.put("maxOutputTokens", 16);
        setThinking(gen, model);
        long t0 = System.nanoTime();
        int status;
        try {
            transport.post(model, b, Duration.ofSeconds(15));
            status = 200;
        } catch (Http.StatusException e) {
            status = e.status;
        } catch (Exception e) {
            status = 0; // timeout / network
        }
        return new Probe(model, status, (System.nanoTime() - t0) / 1_000_000);
    }

    /** 200s first (fastest first), then the rest except not-found ones (newest first as a tie-breaker). */
    static List<String> rank(List<Probe> probes) {
        List<String> out = new ArrayList<>();
        probes.stream().filter(p -> p.status() == 200).sorted(Comparator.comparingLong(Probe::ms))
                .forEach(p -> out.add(p.model()));
        probes.stream().filter(p -> p.status() != 200 && p.status() != 404)
                .sorted(Comparator.comparing((Probe p) -> ModelDiscovery.versionKey(p.model())).reversed())
                .forEach(p -> out.add(p.model()));
        return out;
    }
}
