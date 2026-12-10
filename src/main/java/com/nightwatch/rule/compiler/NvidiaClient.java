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

/** NVIDIA NIM, OpenAI-compatible chat completions (last fallback). */
final class NvidiaClient implements LlmClient {
    private static final String URL = "https://integrate.api.nvidia.com/v1/chat/completions";
    private static final ExecutorService DISCOVERY = Executors.newVirtualThreadPerTaskExecutor();
    private final String key;
    private final CompletableFuture<String> model;

    /** model null: auto-discovered in the background from the provider's model list. */
    NvidiaClient(String key, String model) {
        this.key = key;
        this.model = model != null || key == null
                ? CompletableFuture.completedFuture(model == null ? ModelDiscovery.NVIDIA_DEFAULT : model)
                : CompletableFuture.supplyAsync(() -> ModelDiscovery.nvidia(key), DISCOVERY);
    }

    /** The model in use; waits for discovery at most {@code wait}, then uses the default. */
    String model(Duration wait) {
        try {
            return model.get(wait.toMillis(), TimeUnit.MILLISECONDS);
        } catch (Exception e) {
            return ModelDiscovery.NVIDIA_DEFAULT;
        }
    }

    @Override
    public String name() {
        return "nvidia:" + model.getNow("auto");
    }

    @Override
    public boolean available() {
        return key != null;
    }

    @Override
    public Reply complete(String system, List<Message> messages, Duration timeout) throws Exception {
        long t0 = System.nanoTime();
        ObjectNode b = Http.MAPPER.createObjectNode();
        b.put("model", model(timeout));
        b.put("temperature", 0);
        b.put("max_tokens", 8192);
        ArrayNode msgs = b.putArray("messages");
        msgs.addObject().put("role", "system").put("content", system);
        for (Message m : messages) msgs.addObject().put("role", m.role()).put("content", m.text());
        JsonNode resp = Http.postJson(URL, Map.of("authorization", "Bearer " + key), b, timeout);
        String text = resp.path("choices").path(0).path("message").path("content").asText("");
        text = text.replaceAll("(?s)<think>.*?</think>", ""); // reasoning models
        JsonNode u = resp.path("usage");
        return new Reply(text, 0, u.path("prompt_tokens").asLong(), u.path("completion_tokens").asLong(),
                0, 0, (System.nanoTime() - t0) / 1_000_000);
    }
}
