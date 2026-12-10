package com.nightwatch.rule.compiler;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.Duration;
import java.util.List;
import java.util.Map;

/** NVIDIA NIM, OpenAI-compatible chat completions (last fallback). */
final class NvidiaClient implements LlmClient {
    private static final String URL = "https://integrate.api.nvidia.com/v1/chat/completions";
    private final String key;
    private final String model;

    NvidiaClient(String key, String model) {
        this.key = key;
        this.model = model;
    }

    @Override
    public String name() {
        return "nvidia:" + model;
    }

    @Override
    public boolean available() {
        return key != null;
    }

    @Override
    public Reply complete(String system, List<Message> messages, Duration timeout) throws Exception {
        long t0 = System.nanoTime();
        ObjectNode b = Http.MAPPER.createObjectNode();
        b.put("model", model);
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
