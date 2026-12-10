package com.nightwatch.rule.compiler;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.nightwatch.rule.model.CompiledRuleset;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * Regression for the cold-start bug: Claude 400s on the request options must cost one fast minimal retry on
 * the same model, never a fall-through to slower providers and never a cool-down. Uses a fake HTTP server.
 */
class ClaudeColdStartTest {
    private static final String EFFORT_400 = "{\"type\":\"error\",\"error\":{\"type\":\"invalid_request_error\","
            + "\"message\":\"output_config.effort 'xhigh' is not supported when thinking is disabled on this model.\"}}";
    private HttpServer server;
    private final AtomicInteger calls = new AtomicInteger();
    private final List<String> bodies = java.util.Collections.synchronizedList(new ArrayList<>());

    /** Starts a fake /v1/messages; {@code answer} maps (call number, request body) to (status, response body). */
    private String start(Function<Object[], Object[]> answer) throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor());
        server.createContext("/v1/messages", ex -> {
            String req = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            bodies.add(req);
            Object[] r = answer.apply(new Object[] {calls.incrementAndGet(), req});
            byte[] out = ((String) r[1]).getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders((Integer) r[0], out.length);
            ex.getResponseBody().write(out);
            ex.close();
        });
        server.start();
        return "http://127.0.0.1:" + server.getAddress().getPort() + "/v1/messages";
    }

    @AfterEach
    void stop() {
        if (server != null) server.stop(0);
    }

    /** A valid Claude answer that compiles every key of the request to a simple rule. */
    private static String ok(String requestBody) {
        try {
            JsonNode req = Http.MAPPER.readTree(requestBody);
            JsonNode items = Http.MAPPER.readTree(req.path("messages").path(0).path("content").asText());
            ArrayNode arr = Http.MAPPER.createArrayNode();
            for (JsonNode it : items) {
                ObjectNode o = arr.addObject();
                o.put("key", it.path("key").asInt());
                o.putObject("when").put("fact", "event.amount").put("op", "gt").put("value", 5000);
                o.putObject("then").put("decision", "HOLD").put("reason", "MULE_ACTIVITY").put("freeze", false);
                o.put("stop", false);
            }
            ObjectNode resp = Http.MAPPER.createObjectNode();
            resp.put("stop_reason", "end_turn");
            resp.putArray("content").addObject().put("type", "text").put("text", arr.toString());
            resp.putObject("usage").put("input_tokens", 10).put("output_tokens", 10);
            return resp.toString();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static JsonNode ruleset(String version, int rules) {
        ObjectNode rs = Http.MAPPER.createObjectNode();
        rs.put("version", version);
        rs.putObject("default").put("decision", "APPROVE").put("reason", "NONE");
        ArrayNode arr = rs.putArray("rules");
        for (int i = 0; i < rules; i++) {
            arr.addObject().put("id", version + "-" + i).put("priority", i).put("enabled", true)
                    .put("text", "made-up rule " + version + " number " + i);
        }
        return rs;
    }

    /** A slower fallback that must never be needed. */
    private static final class Slow implements LlmClient {
        final AtomicInteger used = new AtomicInteger();

        public String name() { return "slow"; }
        public boolean available() { return true; }
        public Reply complete(String s, List<Message> m, Duration t) {
            used.incrementAndGet();
            throw new IllegalStateException("slow fallback must not be used");
        }
    }

    @Test
    void first12CallsRejectedStillEveryConcurrentCompileSucceedsOnClaudeFast() throws Exception {
        // Like the API at the cold start: the first 12 requests that carry thinking/effort options get the 400
        // of the bug (a minimal request is accepted); after that everything is accepted.
        AtomicInteger rejected = new AtomicInteger();
        String url = start(a -> {
            String body = (String) a[1];
            boolean options = body.contains("\"thinking\"") || body.contains("\"output_config\"");
            if (options && rejected.incrementAndGet() <= 12) return new Object[] {400, EFFORT_400};
            return new Object[] {200, ok(body)};
        });
        ClaudeClient claude = new ClaudeClient(url, "k", "claude-sonnet-5-5", null, 1.0, true);
        Slow slow = new Slow();
        LlmRuleCompiler compiler = new LlmRuleCompiler(List.of(claude, slow), new CompileCache(), Duration.ofSeconds(5), 4);

        long t0 = System.nanoTime();
        List<CompletableFuture<CompiledRuleset>> all = new ArrayList<>();
        for (int n = 0; n < 12; n++) all.add(compiler.compile(ruleset("COLD" + n, 3)));  // 12 nights start at once
        for (CompletableFuture<CompiledRuleset> f : all) {
            CompiledRuleset rs = f.get(5, TimeUnit.SECONDS);
            assertEquals(3, rs.rules().size(), "every rule compiled by Claude");
        }
        long ms = (System.nanoTime() - t0) / 1_000_000;
        assertTrue(ms < 5000, "cold compiles took " + ms + " ms");
        assertEquals(0, slow.used.get(), "no compile fell through to the slower provider");
        assertTrue(rejected.get() >= 12, "the 400 really happened 12 times");
        assertTrue(claude.available());
        // a later compile: still Claude
        assertEquals(2, compiler.compile(ruleset("LATER", 2)).get(5, TimeUnit.SECONDS).rules().size());
    }

    @Test
    void defaultRequestHasNoOutputConfigAndMinimalRetryHasNoThinking() throws Exception {
        String url = start(a -> (Integer) a[0] == 1 ? new Object[] {400, EFFORT_400} : new Object[] {200, ok((String) a[1])});
        ClaudeClient claude = new ClaudeClient(url, "k", "claude-sonnet-5-5", "xhigh", 1.0, true);
        claude.complete("sys", List.of(new LlmClient.Message("user", "[{\"key\":0,\"text\":\"t\"}]")), Duration.ofSeconds(5));
        assertEquals(2, bodies.size());
        JsonNode full = Http.MAPPER.readTree(bodies.get(0));
        JsonNode minimal = Http.MAPPER.readTree(bodies.get(1));
        assertFalse(full.has("output_config"), "an unsupported effort (xhigh) is never sent");
        assertEquals("between_tools", full.path("thinking").path("type").asText(), "thinking off");
        assertFalse(minimal.has("thinking") || minimal.has("output_config") || minimal.has("fallbacks"));
        assertEquals("ephemeral", minimal.path("system").path(0).path("cache_control").path("type").asText());
    }

    @Test
    void a400NeverCoolsClaudeDown() throws Exception {
        String url = start(a -> new Object[] {400, EFFORT_400});
        ClaudeClient claude = new ClaudeClient(url, "k", "claude-sonnet-5-5", null, 1.0, true);
        assertThrows(Http.StatusException.class, () -> claude.complete("sys",
                List.of(new LlmClient.Message("user", "[]")), Duration.ofSeconds(5)));
        assertEquals(2, calls.get(), "exactly one minimal retry");
        assertTrue(claude.available(), "a 400 does not mark Claude unavailable");
    }

    @Test
    void aCreditErrorCoolsClaudeDown() throws Exception {
        String url = start(a -> new Object[] {400, "{\"type\":\"error\",\"error\":{\"type\":\"invalid_request_error\","
                + "\"message\":\"Your credit balance is too low to access the Anthropic API.\"}}"});
        ClaudeClient claude = new ClaudeClient(url, "k", "claude-sonnet-5-5", null, 1.0, true);
        assertThrows(Http.StatusException.class, () -> claude.complete("sys",
                List.of(new LlmClient.Message("user", "[]")), Duration.ofSeconds(5)));
        assertEquals(1, calls.get(), "no retry on a credit error");
        assertFalse(claude.available());
    }

    @Test
    void a402CoolsClaudeDown() throws Exception {
        String url = start(a -> new Object[] {402, "{\"error\":{\"type\":\"billing_error\"}}"});
        ClaudeClient claude = new ClaudeClient(url, "k", "claude-sonnet-5-5", null, 1.0, true);
        assertThrows(Http.StatusException.class, () -> claude.complete("sys",
                List.of(new LlmClient.Message("user", "[]")), Duration.ofSeconds(5)));
        assertFalse(claude.available());
    }
}
