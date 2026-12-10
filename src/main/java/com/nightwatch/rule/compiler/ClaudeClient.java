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
    /** Efforts Claude 5.5 accepts with thinking turned off. Anything else is never sent. */
    private static final java.util.Set<String> EFFORTS_WITH_THINKING_OFF = java.util.Set.of("low", "medium", "high");
    /** After a credit/auth error Claude is skipped for this long. */
    static final Duration CREDIT_COOL_DOWN = Duration.ofMinutes(5);

    private final String url;
    private volatile long downUntil = System.nanoTime();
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
        this(URL, key, model, effort, budgetUsd, correctiveRetry);
    }

    /** effort: sent only when it is low/medium/high and the model is a Claude 5.5 Sonnet/Haiku; else none. */
    ClaudeClient(String url, String key, String model, String effort, double budgetUsd, boolean correctiveRetry) {
        this.url = url;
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
        return key != null && spentUsd() < budgetUsd && System.nanoTime() - downUntil >= 0;
    }

    static double spentUsd() {
        return SPENT_MICRO_USD.get() / 1_000_000.0;
    }

    @Override
    public Reply complete(String system, List<Message> messages, Duration timeout) throws Exception {
        long t0 = System.nanoTime();
        long deadline = t0 + timeout.toNanos();
        JsonNode resp;
        boolean minimalBody = false;
        try {
            resp = Http.postJson(url, headers(false), body(system, messages, false), timeout);
        } catch (Http.StatusException e) {
            if (creditOrAuth(e)) {
                downUntil = System.nanoTime() + CREDIT_COOL_DOWN.toNanos();
                log.error("Claude credit/auth error, skipping Claude for {} min: {}", CREDIT_COOL_DOWN.toMinutes(), e.getMessage());
                throw e;
            }
            if (e.status != 400) throw e;
            // Any other 400 (effort / thinking / beta / ttl not accepted ...): retry ONCE on the same model with a
            // minimal body. Decided per request, so concurrent calls all get their retry.
            log.warn("Claude rejected the request ({}); retrying once with a minimal body", e.getMessage());
            long left = deadline - System.nanoTime();
            if (left <= 0) throw e;
            minimalBody = true;
            try {
                resp = Http.postJson(url, headers(true), body(system, messages, true), Duration.ofNanos(left));
            } catch (Http.StatusException e2) {
                if (creditOrAuth(e2)) downUntil = System.nanoTime() + CREDIT_COOL_DOWN.toNanos();
                throw e2;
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
                : (minimalBody ? 0 : cw);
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

    /** Errors that will not go away by retrying: no credit, bad key, no permission. */
    static boolean creditOrAuth(Http.StatusException e) {
        String b = e.body.toLowerCase(java.util.Locale.ROOT);
        return e.status == 401 || e.status == 402 || e.status == 403
                || b.contains("credit balance") || b.contains("billing") || b.contains("authentication_error");
    }

    private Map<String, String> headers(boolean minimal) {
        if (minimal || !model.startsWith("claude-sonnet-5-5")) {
            return Map.of("x-api-key", key, "anthropic-version", "2023-06-01");
        }
        return Map.of("x-api-key", key, "anthropic-version", "2023-06-01", "anthropic-beta", FALLBACK_BETA);
    }

    /**
     * Default request: thinking off (where the model can turn it off), NO output_config unless a supported
     * effort was configured explicitly, system block with cache_control (1h TTL). Minimal request: model,
     * max_tokens, system with plain cache_control, messages; nothing else.
     */
    ObjectNode body(String system, List<Message> messages, boolean minimal) {
        ObjectNode b = Http.MAPPER.createObjectNode();
        b.put("model", model);
        b.put("max_tokens", 8192);
        ObjectNode sys = b.putArray("system").addObject();
        sys.put("type", "text");
        sys.put("text", system);
        ObjectNode cc = sys.putObject("cache_control");
        cc.put("type", "ephemeral");
        if (!minimal) cc.put("ttl", "1h"); // rulesets can be > 5 min apart; 1h keeps the prompt cached
        ArrayNode msgs = b.putArray("messages");
        for (Message m : messages) {
            ObjectNode o = msgs.addObject();
            o.put("role", m.role());
            o.put("content", m.text());
        }
        if (minimal) return b;
        boolean effortOk = effort != null && EFFORTS_WITH_THINKING_OFF.contains(effort);
        if (isLegacy(model)) {
            b.put("temperature", 0); // 4.x and older still accept it
        } else if (model.startsWith("claude-sonnet-5-5")) {
            b.putObject("thinking").put("type", "between_tools"); // thinking off (default effort high is accepted)
            if (effortOk) b.putObject("output_config").put("effort", effort);
            b.put("fallbacks", "default"); // server-side retry on another model if a request is refused
        } else if (model.startsWith("claude-haiku-5-5")) {
            b.putObject("thinking").put("type", "disabled"); // allowed at effort high or below (default medium)
            if (effortOk) b.putObject("output_config").put("effort", effort);
        }
        return b; // other models: their defaults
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
