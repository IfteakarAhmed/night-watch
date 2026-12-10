package com.nightwatch.rule.compiler;

import com.fasterxml.jackson.databind.JsonNode;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Picks a fallback model when GEMINI_MODEL / NVIDIA_MODEL are not set, from the provider's own model list.
 * Gemini: the highest-numbered plain "gemini-N.N-flash". NVIDIA: every chat-looking model is probed in
 * parallel with one real compile (a Night 0 text); the fastest one with the exact meaning within 8 s wins (else the fastest
 * valid one).
 */
final class ModelDiscovery {
    private static final Logger log = LoggerFactory.getLogger(ModelDiscovery.class);
    private static final HttpClient CLIENT = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
    static final String GEMINI_DEFAULT = "gemini-2.5-flash";
    static final String NVIDIA_DEFAULT = "minimaxai/minimax-m3.1-flash";
    private static final Pattern GEMINI_FLASH = Pattern.compile("^models/(gemini-(\\d+)(?:\\.(\\d+))?-flash)$");
    /** Ids that are clearly not general chat models. */
    private static final Pattern NOT_CHAT = Pattern.compile(
            "embed|guard|safety|retriever|clip|detector|pii|translate|decider|calibration|starcoder|cosmos|reward|tts|parse|ocr");
    /** A probe that needs the language's rules (not-group, in-list, plain-word enums, look-alike feature). */
    private static final String PROBE_TEXT = "Hold it for the analysts as mule activity and keep checking the rest when "
            + "it is not the case that the customer's segment is one of students, salaried customers, and the total "
            + "amount of the outgoing payments (transfers, MFS cash-outs, card payments or bill payments) of the same "
            + "account in the 30 minutes before this one, the current payment also counted, is more than 40000 Taka.";
    private static final String PROBE_WHEN = "{\"all\":[{\"not\":{\"fact\":\"event.customer.segment\",\"op\":\"in\","
            + "\"value\":[\"STUDENT\",\"SALARIED\"]}},{\"fact\":\"f.out_sum_30m_inc\",\"op\":\"gt\",\"value\":40000}]}";
    private static final long PROBE_LIMIT_MS = 8000;

    private ModelDiscovery() {}

    static String gemini(String key) {
        try {
            JsonNode list = get("https://generativelanguage.googleapis.com/v1beta/models?pageSize=200", Map.of("x-goog-api-key", key));
            String best = null;
            int bestMajor = -1, bestMinor = -1;
            for (JsonNode m : list.path("models")) {
                Matcher mm = GEMINI_FLASH.matcher(m.path("name").asText());
                if (!mm.matches()) continue;
                int major = Integer.parseInt(mm.group(2));
                int minor = mm.group(3) == null ? 0 : Integer.parseInt(mm.group(3));
                if (major > bestMajor || major == bestMajor && minor > bestMinor) {
                    best = mm.group(1);
                    bestMajor = major;
                    bestMinor = minor;
                }
            }
            log.info("Gemini model auto-selected: {}", best == null ? GEMINI_DEFAULT : best);
            return best == null ? GEMINI_DEFAULT : best;
        } catch (Exception e) {
            log.warn("Gemini model discovery failed ({}); using {}", e.toString(), GEMINI_DEFAULT);
            return GEMINI_DEFAULT;
        }
    }

    static String nvidia(String key) {
        List<String> candidates = new ArrayList<>();
        try {
            for (JsonNode m : get("https://integrate.api.nvidia.com/v1/models", Map.of("authorization", "Bearer " + key)).path("data")) {
                String id = m.path("id").asText();
                if (!NOT_CHAT.matcher(id.toLowerCase()).find()) candidates.add(id);
            }
        } catch (Exception e) {
            log.warn("NVIDIA model discovery failed ({}); using {}", e.toString(), NVIDIA_DEFAULT);
            return NVIDIA_DEFAULT;
        }
        String user = "[{\"key\":0,\"text\":" + Http.MAPPER.valueToTree(PROBE_TEXT) + "}]";
        record Probe(String id, long ms, boolean correct) {}
        var exec = Executors.newVirtualThreadPerTaskExecutor();
        List<CompletableFuture<Probe>> probes = new ArrayList<>();
        for (String id : candidates) {
            probes.add(CompletableFuture.supplyAsync(() -> {
                long t0 = System.nanoTime();
                try {
                    LlmClient.Reply r = new NvidiaClient(key, id).complete(LlmRuleCompiler.SYSTEM_PROMPT,
                            List.of(new LlmClient.Message("user", user)), Duration.ofMillis(PROBE_LIMIT_MS));
                    List<Integer> pending = new ArrayList<>(List.of(0));
                    Map<Integer, CompileCache.CompiledText> done = new java.util.HashMap<>();
                    if (!LlmRuleCompiler.absorb(r.text(), pending, done).isEmpty()) return null;
                    JsonNode when = com.nightwatch.rule.model.CompiledRuleJson.toJson(done.get(0).when());
                    boolean correct = sorted(when).toString().equals(sorted(Http.MAPPER.readTree(PROBE_WHEN)).toString())
                            && done.get(0).then().decision() == com.nightwatch.rule.model.Decision.HOLD;
                    return new Probe(id, (System.nanoTime() - t0) / 1_000_000, correct);
                } catch (Exception e) {
                    return null;
                }
            }, exec));
        }
        List<Probe> ok = probes.stream().map(CompletableFuture::join).filter(java.util.Objects::nonNull).toList();
        String chosen = ok.stream().filter(Probe::correct).min(java.util.Comparator.comparingLong(Probe::ms))
                .or(() -> ok.stream().min(java.util.Comparator.comparingLong(Probe::ms)))
                .map(Probe::id).orElse(NVIDIA_DEFAULT);
        log.info("NVIDIA probes (valid within {} ms): {}", PROBE_LIMIT_MS, ok);
        log.info("NVIDIA model auto-selected: {} (probed {} candidates)", chosen, candidates.size());
        return chosen;
    }

    /** all/any children in a fixed order, so the probe check ignores the order of conditions. */
    private static JsonNode sorted(JsonNode c) {
        for (String kind : List.of("all", "any")) {
            if (c.has(kind)) {
                List<JsonNode> kids = new ArrayList<>();
                c.get(kind).forEach(k -> kids.add(sorted(k)));
                kids.sort(java.util.Comparator.comparing(JsonNode::toString));
                var o = Http.MAPPER.createObjectNode();
                kids.forEach(o.putArray(kind)::add);
                return o;
            }
        }
        if (c.has("not")) {
            var o = Http.MAPPER.createObjectNode();
            o.set("not", sorted(c.get("not")));
            return o;
        }
        return c; // compared as text, so BigInteger and int nodes of the same number match
    }

    private static JsonNode get(String url, Map<String, String> headers) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(10)).GET();
        headers.forEach(b::header);
        HttpResponse<String> resp = CLIENT.send(b.build(), HttpResponse.BodyHandlers.ofString());
        if (resp.statusCode() / 100 != 2) throw new Http.StatusException(resp.statusCode(), resp.body());
        return Http.MAPPER.readTree(resp.body());
    }
}
