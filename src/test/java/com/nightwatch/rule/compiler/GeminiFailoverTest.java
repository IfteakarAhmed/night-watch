package com.nightwatch.rule.compiler;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** Offline: Gemini model failover (cool-down per model, provider down after 3 different models fail). */
class GeminiFailoverTest {
    private static final List<LlmClient.Message> MSG = List.of(new LlmClient.Message("user", "[]"));
    private static final Duration T = Duration.ofSeconds(5);

    /** Fake transport: models in {@code down} answer 503, the others a fixed JSON text. */
    private static GeminiClient.Transport fake(Set<String> down, List<String> calls) {
        return (model, body, timeout) -> {
            calls.add(model);
            if (down.contains(model)) {
                throw new Http.StatusException(503, "{\"error\":{\"code\":503,\"status\":\"UNAVAILABLE\"}}");
            }
            return Http.MAPPER.readTree("{\"candidates\":[{\"content\":{\"parts\":[{\"text\":\"from " + model + "\"}]}}]}");
        };
    }

    @Test
    void on503TheNextRankedModelAnswersAtOnceAndTheFailedModelCools() throws Exception {
        List<String> calls = new ArrayList<>();
        GeminiClient g = new GeminiClient(fake(Set.of("m-a"), calls), List.of("m-a", "m-b", "m-c"));
        assertEquals("from m-b", g.complete("sys", MSG, T).text());
        assertEquals(List.of("m-a", "m-b"), calls);
        assertTrue(g.cooling("m-a"));
        assertFalse(g.cooling("m-b"));
        assertTrue(g.available(), "one failed model does not take the provider down");

        calls.clear(); // next compile skips the cooling model
        assertEquals("from m-b", g.complete("sys", MSG, T).text());
        assertEquals(List.of("m-b"), calls);
    }

    @Test
    void providerIsUnavailableOnlyAfterThreeDifferentModelsFailInARow() {
        List<String> calls = new ArrayList<>();
        GeminiClient g = new GeminiClient(fake(Set.of("m-a", "m-b", "m-c"), calls), List.of("m-a", "m-b", "m-c", "m-d"));
        assertThrows(Exception.class, () -> g.complete("sys", MSG, T));
        assertEquals(List.of("m-a", "m-b", "m-c"), calls, "stops after the third failed model");
        assertFalse(g.available());
    }

    @Test
    void twoFailuresThenSuccessKeepsTheProviderUp() throws Exception {
        List<String> calls = new ArrayList<>();
        GeminiClient g = new GeminiClient(fake(Set.of("m-a", "m-b"), calls), List.of("m-a", "m-b", "m-c"));
        assertEquals("from m-c", g.complete("sys", MSG, T).text());
        assertTrue(g.available());
    }

    @Test
    void requestErrorsAreNotModelTrouble() {
        assertFalse(GeminiClient.modelTrouble(new Http.StatusException(400, "{\"error\":\"INVALID_ARGUMENT\"}")));
        assertTrue(GeminiClient.modelTrouble(new Http.StatusException(429, "{}")));
        assertTrue(GeminiClient.modelTrouble(new Http.StatusException(503, "{}")));
        assertTrue(GeminiClient.modelTrouble(new Http.StatusException(400, "The model is overloaded")));
    }

    @Test
    void rankingPutsProbeSuccessesFirstFastestFirstNotByVersionAlone() {
        List<String> r = GeminiClient.rank(List.of(
                new GeminiClient.Probe("gemini-3.8-flash", 503, 300),
                new GeminiClient.Probe("gemini-3.5-flash", 200, 900),
                new GeminiClient.Probe("gemini-3.6-flash", 200, 400),
                new GeminiClient.Probe("gemini-2.5-flash", 404, 100),
                new GeminiClient.Probe("gemini-3.7-flash", 503, 300)));
        assertEquals(List.of("gemini-3.6-flash", "gemini-3.5-flash", "gemini-3.8-flash", "gemini-3.7-flash"), r);
    }
}
