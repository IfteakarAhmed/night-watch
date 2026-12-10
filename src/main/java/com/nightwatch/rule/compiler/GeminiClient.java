package com.nightwatch.rule.compiler;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/** Google Gemini generateContent (first fallback). Asks for JSON output at temperature 0. */
final class GeminiClient implements LlmClient {
    private static final ExecutorService DISCOVERY = Executors.newVirtualThreadPerTaskExecutor();
    private final String key;
    private final CompletableFuture<String> model;

    /** model null: auto-discovered in the background from the provider's model list. */
    GeminiClient(String key, String model) {
        this.key = key;
        this.model = model != null || key == null
                ? CompletableFuture.completedFuture(model == null ? ModelDiscovery.GEMINI_DEFAULT : model)
                : CompletableFuture.supplyAsync(() -> ModelDiscovery.gemini(key), DISCOVERY);
    }

    /** The model in use; waits for discovery at most {@code wait}, then uses the default. */
    String model(Duration wait) {
        try {
            return model.get(wait.toMillis(), TimeUnit.MILLISECONDS);
        } catch (Exception e) {
            return ModelDiscovery.GEMINI_DEFAULT;
        }
    }

    @Override
    public String name() {
        return "gemini:" + model.getNow("auto");
    }

    @Override
    public boolean available() {
        return key != null;
    }

    @Override
    public Reply complete(String system, List<Message> messages, Duration timeout) throws Exception {
        long t0 = System.nanoTime();
        String model = model(timeout);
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
        if (model.contains("2.5-flash")) gen.putObject("thinkingConfig").put("thinkingBudget", 0);
        String url = "https://generativelanguage.googleapis.com/v1beta/models/" + model + ":generateContent";
        JsonNode resp = Http.postJson(url, Map.of("x-goog-api-key", key), b, timeout);
        StringBuilder text = new StringBuilder();
        for (JsonNode part : resp.path("candidates").path(0).path("content").path("parts")) {
            if (!part.path("thought").asBoolean(false)) text.append(part.path("text").asText(""));
        }
        JsonNode u = resp.path("usageMetadata");
        return new Reply(text.toString(), 0, u.path("promptTokenCount").asLong(), u.path("candidatesTokenCount").asLong(),
                u.path("cachedContentTokenCount").asLong(), 0, (System.nanoTime() - t0) / 1_000_000);
    }
}
