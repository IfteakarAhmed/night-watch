package com.nightwatch.rule.compiler;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.nightwatch.rule.RuleCompiler;
import com.nightwatch.rule.compiler.CompileCache.CompiledText;
import com.nightwatch.rule.model.CompiledRule;
import com.nightwatch.rule.model.CompiledRuleJson;
import com.nightwatch.rule.model.CompiledRuleset;
import com.nightwatch.rule.model.Decision;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Compiles the English rule texts of a ruleset with an LLM (Rule Language §1, keyword table §2).
 *
 * <ul>
 *   <li>Texts are cached by sha256 across all sessions; only uncached texts are sent.</li>
 *   <li>One LLM call per ruleset for its uncached texts (rulesets larger than {@code rulesPerCall}
 *       are split into parallel calls to stay inside the per-call timeout).</li>
 *   <li>Providers in order Claude -> Gemini -> NVIDIA NIM. Each output is validated strictly; an
 *       invalid answer gets one corrective retry on the same provider, then the next provider.</li>
 *   <li>id, priority and enabled come from the ruleset JSON, never from the LLM. Disabled rules are
 *       left out (they are skipped completely at run time).</li>
 *   <li>A rule no provider could compile is dropped; if none compiled, the future fails so the caller
 *       keeps the previous ruleset (RULES_UPDATE) or the default only (SESSION_START).</li>
 * </ul>
 */
public class LlmRuleCompiler implements RuleCompiler {
    private static final Logger log = LoggerFactory.getLogger(LlmRuleCompiler.class);
    private static final CompileCache GLOBAL_CACHE = new CompileCache();
    /** Same integer handling as the event parser, so compiled values compare like event values. */
    static final ObjectMapper MAPPER = new ObjectMapper().enable(DeserializationFeature.USE_BIG_INTEGER_FOR_INTS);
    private static final ExecutorService EXEC = Executors.newVirtualThreadPerTaskExecutor();
    private static final long WAIT_FOR_OTHERS_MS = 60_000;
    static final String SYSTEM_PROMPT = loadPrompt();

    private final List<LlmClient> clients;
    private final CompileCache cache;
    private final Duration callTimeout;
    private final int rulesPerCall;

    /** Production constructor: keys and models from the environment / .env, process-wide cache. */
    public LlmRuleCompiler() {
        this(CompilerConfig.fromEnv());
    }

    public LlmRuleCompiler(CompilerConfig cfg) {
        this(providers(cfg), GLOBAL_CACHE, cfg.callTimeout(), cfg.rulesPerCall());
    }

    LlmRuleCompiler(List<LlmClient> clients, CompileCache cache, Duration callTimeout, int rulesPerCall) {
        this.clients = List.copyOf(clients);
        this.cache = cache;
        this.callTimeout = callTimeout;
        this.rulesPerCall = Math.max(1, rulesPerCall);
        if (clients.stream().noneMatch(LlmClient::available)) {
            log.warn("No LLM provider has a key: rule texts cannot be compiled (set ANTHROPIC_API_KEY)");
        }
    }

    /**
     * Provider order. CLAUDE_STRATEGY=sonnet (default): Claude (CLAUDE_MODEL) -> Gemini -> NVIDIA.
     * CLAUDE_STRATEGY=haiku_first: Haiku (CLAUDE_HAIKU_MODEL, no same-model retry) -> Claude
     * (CLAUDE_MODEL, with its corrective retry) -> Gemini -> NVIDIA. Both Claude models share the budget.
     */
    static List<LlmClient> providers(CompilerConfig cfg) {
        List<LlmClient> out = new ArrayList<>();
        if ("haiku_first".equals(cfg.claudeStrategy())) {
            out.add(new ClaudeClient(cfg.anthropicKey(), cfg.claudeHaikuModel(), cfg.claudeEffort(), cfg.claudeBudgetUsd(), false));
        } else if (!"sonnet".equals(cfg.claudeStrategy())) {
            log.warn("Unknown CLAUDE_STRATEGY '{}': using sonnet", cfg.claudeStrategy());
        }
        out.add(new ClaudeClient(cfg.anthropicKey(), cfg.claudeModel(), cfg.claudeEffort(), cfg.claudeBudgetUsd()));
        out.add(new GeminiClient(cfg.geminiKey(), cfg.geminiModel()));
        out.add(new NvidiaClient(cfg.nvidiaKey(), cfg.nvidiaModel()));
        return out;
    }

    /** Total Claude spend of this process so far, in USD. */
    public static double claudeSpentUsd() {
        return ClaudeClient.spentUsd();
    }

    @Override
    public CompletableFuture<CompiledRuleset> compile(JsonNode rulesetJson) {
        return CompletableFuture.supplyAsync(() -> compileNow(rulesetJson), EXEC);
    }

    private record Job(String text, String hash, CompletableFuture<CompiledText> future) {}

    CompiledRuleset compileNow(JsonNode rs) {
        long t0 = System.nanoTime();
        String version = rs.path("version").asText("");
        JsonNode def = rs.path("default");
        Decision defDecision = parseDecision(def.path("decision").asText("APPROVE"));
        String defReason = def.path("reason").asText("NONE");

        List<JsonNode> rules = new ArrayList<>();
        for (JsonNode r : rs.path("rules")) {
            if (r.path("enabled").asBoolean(true)) rules.add(r);
        }
        List<CompletableFuture<CompiledText>> futures = new ArrayList<>();
        List<Job> mine = new ArrayList<>();
        Map<String, Job> mineByHash = new HashMap<>();
        for (JsonNode r : rules) {
            String text = r.path("text").asText("");
            String hash = CompileCache.sha256(text);
            Job own = mineByHash.get(hash);
            if (own != null) {
                futures.add(own.future());
                continue;
            }
            CompletableFuture<CompiledText> f = new CompletableFuture<>();
            CompletableFuture<CompiledText> existing = cache.claim(hash, f);
            if (existing == null) {
                Job j = new Job(text, hash, f);
                mine.add(j);
                mineByHash.put(hash, j);
                futures.add(f);
            } else {
                futures.add(existing);
            }
        }
        translate(mine);

        List<CompiledRule> out = new ArrayList<>();
        for (int i = 0; i < rules.size(); i++) {
            JsonNode r = rules.get(i);
            String id = r.path("id").asText();
            try {
                CompiledText ct = futures.get(i).get(WAIT_FOR_OTHERS_MS, TimeUnit.MILLISECONDS);
                out.add(new CompiledRule(id, r.path("priority").asInt(), true, ct.when(), ct.then(), ct.stop()));
            } catch (Exception e) {
                log.error("Ruleset {}: rule {} could not be compiled and is left out: {}", version, id, e.toString());
            }
        }
        log.info("Ruleset {} compiled: {}/{} enabled rules ({} sent to the LLM) in {} ms", version, out.size(),
                rules.size(), mine.size(), (System.nanoTime() - t0) / 1_000_000);
        if (!rules.isEmpty() && out.isEmpty()) {
            throw new CompletionException(new IllegalStateException("no rule of ruleset " + version + " compiled"));
        }
        return new CompiledRuleset(version, defDecision, defReason, out);
    }

    private void translate(List<Job> jobs) {
        if (jobs.isEmpty()) return;
        List<Future<?>> running = new ArrayList<>();
        for (int from = 0; from < jobs.size(); from += rulesPerCall) {
            List<Job> chunk = jobs.subList(from, Math.min(jobs.size(), from + rulesPerCall));
            running.add(EXEC.submit(() -> translateChunk(chunk)));
        }
        for (Future<?> f : running) {
            try {
                f.get();
            } catch (Exception e) {
                log.error("compile task failed: {}", e.toString());
            }
        }
    }

    /** Compiles one chunk with the providers in order; always completes every job's future. */
    private void translateChunk(List<Job> chunk) {
        Map<Integer, CompiledText> done = new HashMap<>();
        List<Integer> pending = new ArrayList<>();
        for (int i = 0; i < chunk.size(); i++) pending.add(i);
        try {
            for (LlmClient c : clients) {
                if (pending.isEmpty()) break;
                if (c.available()) attempt(c, chunk, pending, done);
            }
        } catch (RuntimeException e) {
            log.error("unexpected compile error: {}", e.toString());
        } finally {
            for (int i = 0; i < chunk.size(); i++) {
                Job j = chunk.get(i);
                CompiledText ct = done.get(i);
                if (ct != null) {
                    j.future().complete(ct);
                } else {
                    cache.forget(j.hash(), j.future());
                    j.future().completeExceptionally(new IllegalStateException("no provider compiled: " + j.text()));
                }
            }
        }
    }

    /** One provider: a call, and one corrective retry if some items were invalid or missing. */
    private void attempt(LlmClient c, List<Job> chunk, List<Integer> pending, Map<Integer, CompiledText> done) {
        List<LlmClient.Message> msgs = new ArrayList<>();
        msgs.add(new LlmClient.Message("user", userMessage(chunk, pending)));
        int rounds = c.correctiveRetry() ? 2 : 1;
        for (int round = 0; round < rounds && !pending.isEmpty(); round++) {
            LlmClient.Reply reply;
            try {
                reply = c.complete(SYSTEM_PROMPT, msgs, timeoutFor(pending.size()));
            } catch (Exception e) {
                log.warn("{} failed: {}", c.name(), e.toString());
                return;
            }
            log.info("{}: {} ms, in={} out={} cacheRead={} cacheWrite={} cost=${}", c.name(), reply.millis(),
                    reply.inputTokens(), reply.outputTokens(), reply.cacheReadTokens(), reply.cacheWriteTokens(),
                    String.format("%.5f", reply.costUsd()));
            List<String> problems = absorb(reply.text(), pending, done);
            if (problems.isEmpty()) return;
            log.warn("{} output rejected (round {}): {}", c.name(), round + 1, problems);
            msgs.add(new LlmClient.Message("assistant", reply.text()));
            msgs.add(new LlmClient.Message("user", "Your answer has these problems:\n- " + String.join("\n- ", problems)
                    + "\nAnswer again with the complete corrected JSON array for every key of my first message, and nothing else."));
        }
    }

    private Duration timeoutFor(int texts) {
        return callTimeout.plusSeconds(Math.max(0, texts - 2));
    }

    static String userMessage(List<Job> chunk, List<Integer> keys) {
        ArrayNode arr = JsonNodeFactory.instance.arrayNode();
        for (int k : keys) arr.addObject().put("key", k).put("text", chunk.get(k).text());
        return arr.toString();
    }

    /**
     * Takes every valid item of the model's answer whose key is still pending; returns the problems
     * (empty when nothing is pending any more).
     */
    static List<String> absorb(String text, List<Integer> pending, Map<Integer, CompiledText> done) {
        List<String> problems = new ArrayList<>();
        JsonNode arr;
        try {
            arr = extractArray(text);
        } catch (Exception e) {
            problems.add("the answer is not a JSON array (" + e.getMessage() + ")");
            return problems;
        }
        for (JsonNode item : arr) {
            JsonNode k = item.path("key");
            if (!k.isIntegralNumber() || !pending.contains(k.asInt())) continue;
            int key = k.asInt();
            List<String> errs = CompiledRuleValidator.validate(item);
            if (!errs.isEmpty()) {
                for (String e : errs) problems.add("key " + key + ": " + e);
                continue;
            }
            try {
                done.put(key, toCompiled(item));
                pending.remove(Integer.valueOf(key));
            } catch (RuntimeException e) {
                problems.add("key " + key + ": " + e.getMessage());
            }
        }
        for (int key : pending) {
            if (problems.stream().noneMatch(p -> p.startsWith("key " + key + ":"))) problems.add("key " + key + ": missing from the answer");
        }
        return problems;
    }

    static JsonNode extractArray(String text) throws IOException {
        String s = text.strip();
        int a = s.indexOf('[');
        int o = s.indexOf('{');
        JsonNode n;
        if (a >= 0 && (o < 0 || a < o)) {
            n = MAPPER.readTree(s.substring(a, s.lastIndexOf(']') + 1));
        } else {
            n = MAPPER.readTree(s.substring(Math.max(0, o), s.lastIndexOf('}') + 1));
        }
        if (n.isObject() && !n.has("when")) { // e.g. {"rules":[...]}
            for (Iterator<JsonNode> it = n.elements(); it.hasNext(); ) {
                JsonNode v = it.next();
                if (v.isArray()) return v;
            }
        }
        if (n.isObject()) return JsonNodeFactory.instance.arrayNode().add(n); // a single item
        if (!n.isArray()) throw new IOException("not an array");
        return n;
    }

    static CompiledText toCompiled(JsonNode item) {
        JsonNode when = normalize(item.get("when").deepCopy());
        ObjectNode then = (ObjectNode) item.get("then").deepCopy();
        if (!then.path("freeze").isBoolean()) then.put("freeze", false);
        return new CompiledText(CompiledRuleJson.parseCondition(when), CompiledRuleJson.parseOutcome(then),
                item.get("stop").asBoolean());
    }

    /** is_missing ignores its value: store null so every compile of it looks the same. */
    private static JsonNode normalize(JsonNode c) {
        if (c.has("all") || c.has("any")) {
            for (JsonNode child : c.has("all") ? c.get("all") : c.get("any")) normalize(child);
        } else if (c.has("not")) {
            normalize(c.get("not"));
        } else if ("is_missing".equals(c.path("op").asText())) {
            ((ObjectNode) c).putNull("value");
        }
        return c;
    }

    private static Decision parseDecision(String s) {
        try {
            return Decision.valueOf(s);
        } catch (IllegalArgumentException e) {
            return Decision.APPROVE;
        }
    }

    private static String loadPrompt() {
        try (InputStream in = LlmRuleCompiler.class.getResourceAsStream("/compiler_prompt.txt")) {
            if (in == null) throw new IllegalStateException("compiler_prompt.txt not on the classpath");
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }
}
