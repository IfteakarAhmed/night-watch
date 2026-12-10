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
 * <p>Quota protection (free tier: 20 generate requests per model per day). Gemini is only reached when Claude
 * failed (it comes after Claude in the chain). The model list comes from ListModels (not a generate request) at
 * startup and every 30 minutes. Which models work is learned only from real compiles: a model that answered a
 * real compile ranks first next time; version number is only a tie-break. The single generate request outside
 * a real compile is ONE tiny probe at startup on the top candidate; none on the others, none after a cool-down.
 * GEMINI_MODEL pins a single model.
 */
final class GeminiClient implements LlmClient {
    private static final Logger log = LoggerFactory.getLogger(GeminiClient.class);
    static final Duration COOL_DOWN = Duration.ofSeconds(60);
    static final int FAILED_MODELS_BEFORE_DOWN = 3;
    private static final Duration RELIST = Duration.ofMinutes(30);
    private static final ScheduledExecutorService SCHEDULER = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "gemini-probe");
        t.setDaemon(true);
        return t;
    });

    /** One generateContent request to one model; throws {@link Http.StatusException} on non-2xx. */
    interface Transport {
        JsonNode post(String model, JsonNode body, Duration timeout) throws Exception;
    }

    /** ListModels: the flash candidates of the key's catalogue (no generate request). */
    interface Lister {
        List<String> list() throws Exception;
    }

    private final boolean hasKey;
    private final Transport transport;
    private final Lister lister;
    private final boolean pinned;
    private volatile List<String> catalogue = List.of();
    /** nanoTime of each model's last 200 (real compile, or the one startup probe). */
    private final Map<String, Long> lastOk = new ConcurrentHashMap<>();
    private final Set<String> notFound = ConcurrentHashMap.newKeySet();
    private volatile List<String> ranking;
    private final CompletableFuture<Void> firstRanking = new CompletableFuture<>();
    private final Map<String, Long> coolUntil = new ConcurrentHashMap<>();
    private final Set<String> failedInARow = new LinkedHashSet<>();
    private final Set<String> noThinking = ConcurrentHashMap.newKeySet();
    private volatile long downUntil = System.nanoTime();

    /** model null: ranked from ListModels + real compiles; otherwise only that model is used. */
    GeminiClient(String key, String model) {
        this(key == null ? null : (m, body, timeout) -> Http.postJson(
                        "https://generativelanguage.googleapis.com/v1beta/models/" + m + ":generateContent",
                        Map.of("x-goog-api-key", key), body, timeout),
                key == null ? null : () -> ModelDiscovery.geminiCandidates(key),
                model, key != null && model == null);
    }

    /** For tests: a fixed ranking over a fake transport (no listing, no probe). */
    GeminiClient(Transport transport, List<String> ranking) {
        this(transport, null, null, false);
        this.ranking = List.copyOf(ranking);
    }

    /** schedule: run the startup round (list + one probe) now and re-list every 30 minutes in the background. */
    GeminiClient(Transport transport, Lister lister, String pinnedModel, boolean schedule) {
        this.hasKey = transport != null;
        this.transport = transport;
        this.lister = lister;
        this.pinned = pinnedModel != null;
        this.ranking = pinnedModel == null ? List.of() : List.of(pinnedModel);
        if (schedule && lister != null) {
            SCHEDULER.execute(this::startup);
            SCHEDULER.scheduleWithFixedDelay(this::relist, RELIST.toMinutes(), RELIST.toMinutes(), TimeUnit.MINUTES);
        } else {
            firstRanking.complete(null);
        }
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
                learned(m, true);
                return r;
            } catch (Exception e) {
                if (!modelTrouble(e)) throw e; // e.g. 400: the compiler decides (retry / next provider)
                last = e;
                if (e instanceof Http.StatusException se && se.status == 404) notFound.add(m);
                learned(m, false);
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

    // ---------- ranking: ListModels + what real compiles taught us ----------

    /** Startup: list the models, then ONE tiny generate probe on the top candidate only. */
    void startup() {
        try {
            relist();
            List<String> r = ranking;
            if (!r.isEmpty()) probeOnce(r.get(0));
        } finally {
            firstRanking.complete(null);
        }
    }

    /** ListModels only (no generate request); keeps what real compiles taught us. */
    void relist() {
        if (lister == null || pinned) return;
        try {
            catalogue = List.copyOf(lister.list());
            notFound.clear(); // a fresh catalogue: forget old 404s
            rerank();
            log.info("Gemini models {} (ranking {})", catalogue, ranking);
        } catch (Exception e) {
            log.warn("Gemini ListModels failed: {}", e.toString());
        }
    }

    private void probeOnce(String model) {
        ObjectNode b = Http.MAPPER.createObjectNode();
        b.putArray("contents").addObject().put("role", "user").putArray("parts").addObject().put("text", "Reply with: ok");
        ObjectNode gen = b.putObject("generationConfig");
        gen.put("maxOutputTokens", 16);
        setThinking(gen, model);
        try {
            transport.post(model, b, Duration.ofSeconds(15));
            learned(model, true);
        } catch (Exception e) {
            if (e instanceof Http.StatusException se && se.status == 404) notFound.add(model);
            coolUntil.put(model, System.nanoTime() + COOL_DOWN.toNanos());
            learned(model, false);
            log.info("Gemini startup probe of {} failed: {}", model, e.toString());
        }
    }

    private void learned(String model, boolean ok) {
        if (ok) lastOk.put(model, System.nanoTime());
        else lastOk.remove(model);
        if (!pinned && lister != null) rerank();
    }

    private void rerank() {
        ranking = rank(catalogue, lastOk, notFound);
    }

    /** Models that answered a real compile first (latest success first), then the rest newest first. */
    static List<String> rank(List<String> catalogue, Map<String, Long> lastOk, Set<String> notFound) {
        Comparator<String> byVersion = Comparator.comparing(ModelDiscovery::versionKey).reversed();
        List<String> worked = new ArrayList<>(), rest = new ArrayList<>();
        for (String m : catalogue) {
            if (notFound.contains(m)) continue;
            (lastOk.containsKey(m) ? worked : rest).add(m);
        }
        worked.sort(Comparator.comparing((String m) -> lastOk.get(m)).reversed());
        rest.sort(byVersion);
        worked.addAll(rest);
        return worked;
    }
}
