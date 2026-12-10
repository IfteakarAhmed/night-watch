package com.nightwatch.rule.compiler;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Claude Messages API over raw HTTP. The system prompt carries cache_control so repeated compiles
 * only pay cache reads. Spend is tracked process-wide; above the budget the provider turns itself off.
 *
 * Note: claude-sonnet-5-5 rejects non-default temperature (HTTP 400), so no temperature is sent to
 * Claude 5-generation models; determinism comes from the text-hash cache instead.
 */
final class ClaudeClient implements LlmClient {
    private static final Logger log = LoggerFactory.getLogger(ClaudeClient.class);
    private static final String URL = "https://api.anthropic.com/v1/messages";
    private static final String FALLBACK_BETA = "server-side-fallback-2026-07-01";
    /** Process-wide spend in micro-dollars (shared by every session). */
    static final AtomicLong SPENT_MICRO_USD = new AtomicLong();
    /**
     * Set after a 400 on the full request (refusal-fallback beta, thinking or effort not accepted for
     * this model): later calls send only model, max_tokens, system and messages.
     */
    private static volatile boolean minimal = false;
    /** Set if the API refuses {"ttl":"1h"} on cache_control: later calls use the default 5-minute TTL. */
    private static volatile boolean ttl1hRejected = false;

    private final String key;
    private final String model;
    private final String effort;
    private final double budgetUsd;

    private final boolean correctiveRetry;

    ClaudeClient(String key, String model, String effort, double budgetUsd) {
        this(key, model, effort, budgetUsd, true);
    }

    /** correctiveRetry=false: an invalid answer goes straight to the next provider (haiku_first). */
    ClaudeClient(String key, String model, String effort, double budgetUsd, boolean correctiveRetry) {
        this.key = key;
        this.model = model;
        this.effort = effort;
        this.budgetUsd = budgetUsd;
        this.correctiveRetry = correctiveRetry;
    }

    @Override
    public boolean correctiveRetry() {
        return correctiveRetry;
    }

    @Override
    public String name() {
        return "claude:" + model;
    }

    @Override
    public boolean available() {
        return key != null && spentUsd() < budgetUsd;
    }

    static double spentUsd() {
        return SPENT_MICRO_USD.get() / 1_000_000.0;
    }

    @Override
    public Reply complete(String system, List<Message> messages, Duration timeout) throws Exception {
        long t0 = System.nanoTime();
        JsonNode resp = null;
        for (int attempt = 0; resp == null; attempt++) {
            boolean usedLongTtl = !ttl1hRejected;
            try {
                resp = Http.postJson(URL, headers(), body(system, messages), timeout);
            } catch (Http.StatusException e) {
                if (e.status != 400 || attempt >= 2) throw e;
                if (usedLongTtl && (e.body.contains("ttl") || e.body.contains("cache_control"))) {
                    log.warn("Claude rejected the 1-hour cache TTL ({}); using the default 5 minutes", e.getMessage());
                    ttl1hRejected = true;
                } else if (!minimal) {
                    log.warn("Claude rejected the full request ({}); retrying with a minimal one", e.getMessage());
                    minimal = true;
                } else {
                    throw e;
                }
            }
        }
        JsonNode u = resp.path("usage");
        long in = u.path("input_tokens").asLong();
        long out = u.path("output_tokens").asLong();
        long cr = u.path("cache_read_input_tokens").asLong();
        long cw = u.path("cache_creation_input_tokens").asLong();
        JsonNode split = u.path("cache_creation");
        long cw1h = split.has("ephemeral_1h_input_tokens") || split.has("ephemeral_5m_input_tokens")
                ? split.path("ephemeral_1h_input_tokens").asLong()
                : (ttl1hRejected ? 0 : cw);
        double cost = Pricing.of(model).cost(in, out, cr, cw - cw1h, cw1h);
        SPENT_MICRO_USD.addAndGet(Math.round(cost * 1_000_000));
        String stop = resp.path("stop_reason").asText("");
        if (!stop.equals("end_turn") && !stop.equals("stop_sequence")) {
            throw new IllegalStateException("Claude stop_reason=" + stop);
        }
        StringBuilder text = new StringBuilder();
        for (JsonNode block : resp.path("content")) {
            if ("text".equals(block.path("type").asText())) text.append(block.path("text").asText());
        }
        return new Reply(text.toString(), cost, in, out, cr, cw, (System.nanoTime() - t0) / 1_000_000);
    }

    private Map<String, String> headers() {
        if (minimal || !model.startsWith("claude-sonnet-5-5")) {
            return Map.of("x-api-key", key, "anthropic-version", "2023-06-01");
        }
        return Map.of("x-api-key", key, "anthropic-version", "2023-06-01", "anthropic-beta", FALLBACK_BETA);
    }

    private ObjectNode body(String system, List<Message> messages) {
        ObjectNode b = Http.MAPPER.createObjectNode();
        b.put("model", model);
        b.put("max_tokens", 8192);
        ObjectNode sys = b.putArray("system").addObject();
        sys.put("type", "text");
        sys.put("text", system);
        ObjectNode cc = sys.putObject("cache_control");
        cc.put("type", "ephemeral");
        if (!ttl1hRejected) cc.put("ttl", "1h"); // rulesets can be > 5 min apart; 1h keeps the prompt cached
        ArrayNode msgs = b.putArray("messages");
        for (Message m : messages) {
            ObjectNode o = msgs.addObject();
            o.put("role", m.role());
            o.put("content", m.text());
        }
        if (minimal) return b;
        if (isLegacy(model)) {
            b.put("temperature", 0); // 4.x and older still accept it
        } else if (model.startsWith("claude-sonnet-5-5")) {
            b.putObject("thinking").put("type", "between_tools"); // thinking off: fastest translation
            b.putObject("output_config").put("effort", effort);
            b.put("fallbacks", "default"); // server-side retry on another model if a request is refused
        } else if (model.startsWith("claude-haiku-5-5")) {
            b.putObject("thinking").put("type", "disabled"); // allowed at effort high or below
            b.putObject("output_config").put("effort", effort);
        } else {
            b.putObject("output_config").put("effort", "low");
        }
        return b;
    }

    private static boolean isLegacy(String model) {
        return model.contains("-4-") || model.contains("-3-") || model.endsWith("-4") || model.contains("-3.");
    }

    /** USD per million tokens: input, output, cache read, cache write (5-minute TTL). */
    record Pricing(double in, double out, double cacheRead, double cacheWrite) {
        static Pricing of(String model) {
            if (model.startsWith("claude-sonnet-5-5")) return new Pricing(2.00, 10.00, 0.10, 2.50);
            if (model.startsWith("claude-sonnet")) return new Pricing(3.00, 15.00, 0.30, 3.75);
            if (model.startsWith("claude-haiku-5-5")) return new Pricing(0.10, 0.50, 0.01, 0.125);
            if (model.startsWith("claude-haiku")) return new Pricing(1.00, 5.00, 0.10, 1.25);
            if (model.startsWith("claude-opus-5-5")) return new Pricing(4.00, 20.00, 0.20, 5.00);
            return new Pricing(10.00, 50.00, 1.00, 12.50); // unknown: assume the most expensive tier
        }

        /** A 1-hour cache write costs 2x the input price (a 5-minute one 1.25x, {@link #cacheWrite}). */
        double cost(long inTok, long outTok, long readTok, long write5mTok, long write1hTok) {
            return (inTok * in + outTok * out + readTok * cacheRead + write5mTok * cacheWrite + write1hTok * 2 * in)
                    / 1_000_000.0;
        }

        /**
         * Estimated $ per ruleset call for a prompt of {@code promptTok} cached tokens plus {@code inTok}
         * fresh input and {@code outTok} output, by cache TTL and gap between compiles.
         */
        String estimate(String model, long promptTok, long inTok, long outTok) {
            double hit = cost(inTok, outTok, promptTok, 0, 0);
            double miss5m = cost(inTok, outTok, 0, promptTok, 0);
            double miss1h = cost(inTok, outTok, 0, 0, promptTok);
            return String.format(
                    "%s, prompt %d cached tokens, ~%d in / ~%d out per ruleset:%n"
                    + "  calls < 5 min apart : 5m TTL $%.5f | 1h TTL $%.5f (cache hit either way)%n"
                    + "  calls 5-60 min apart: 5m TTL $%.5f (re-write each time) | 1h TTL $%.5f (hit)%n"
                    + "  calls > 60 min apart: 5m TTL $%.5f | 1h TTL $%.5f (re-write at 2x)%n"
                    + "  first call of a cold cache: 5m TTL $%.5f | 1h TTL $%.5f",
                    model, promptTok, inTok, outTok, hit, hit, miss5m, hit, miss5m, miss1h, miss5m, miss1h);
        }
    }
}
