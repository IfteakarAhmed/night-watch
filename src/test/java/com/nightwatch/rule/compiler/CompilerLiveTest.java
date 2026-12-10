package com.nightwatch.rule.compiler;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.nightwatch.rule.model.CompiledRule;
import com.nightwatch.rule.model.CompiledRuleJson;
import com.nightwatch.rule.model.CompiledRuleset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Runs every case of compiler_cases.json through the real LLM and compares meaning exactly.
 * Runs only when LIVE_PROVIDER is set (so a plain "mvn test" never spends money) and the provider's key is
 * set (environment or .env): LIVE_PROVIDER=claude | gemini | nvidia | all; ruleset size with LIVE_RULESET_SIZE.
 */
class CompilerLiveTest {

    @Test
    void compilesEveryCaseExactly() throws Exception {
        CompilerConfig cfg = CompilerConfig.fromEnv();
        String which = System.getenv("LIVE_PROVIDER");
        assumeTrue(which != null, "LIVE_PROVIDER not set: live compile skipped");
        List<LlmClient> clients = switch (which) {
            case "gemini" -> List.of(new GeminiClient(cfg.geminiKey(), cfg.geminiModel()));
            case "nvidia" -> List.of(new NvidiaClient(cfg.nvidiaKey(), cfg.nvidiaModel()));
            case "all" -> LlmRuleCompiler.providers(cfg);
            // Claude only, in the order CLAUDE_STRATEGY gives (sonnet | haiku_first)
            default -> LlmRuleCompiler.providers(cfg).stream().filter(c -> c instanceof ClaudeClient).toList();
        };
        assumeTrue(clients.stream().anyMatch(LlmClient::available), "no key for LIVE_PROVIDER=" + which + ": live compile skipped");
        for (LlmClient c : clients) { // let model auto-discovery finish so the run uses the selected model
            if (c instanceof GeminiClient g) System.out.println("  Gemini ranking: " + g.ranking(java.time.Duration.ofSeconds(60)));
            if (c instanceof NvidiaClient n) System.out.println("  NVIDIA model: " + n.model(java.time.Duration.ofSeconds(60)));
        }

        List<String> calls = java.util.Collections.synchronizedList(new ArrayList<>());
        List<LlmClient.Reply> claudeReplies = java.util.Collections.synchronizedList(new ArrayList<>());
        clients = clients.stream().<LlmClient>map(c -> new Recording(c, calls, claudeReplies)).toList();
        LlmRuleCompiler compiler = new LlmRuleCompiler(clients, new CompileCache(), cfg.callTimeout(), cfg.rulesPerCall());
        List<CompilerCases.Case> cases = CompilerCases.load();
        int size = Integer.parseInt(System.getenv().getOrDefault("LIVE_RULESET_SIZE", "4"));
        Map<String, CompiledRule> got = new HashMap<>();
        List<String> timing = new ArrayList<>();
        double before = ClaudeClient.spentUsd();
        for (int from = 0, n = 0; from < cases.size(); from += size, n++) {
            List<CompilerCases.Case> part = cases.subList(from, Math.min(cases.size(), from + size));
            double c0 = ClaudeClient.spentUsd();
            long t0 = System.nanoTime();
            CompiledRuleset rs = null;
            try {
                rs = compiler.compile(ruleset("LIVE-" + n, part)).get();
            } catch (Exception e) { // nothing compiled: every case of this ruleset is reported as NOT COMPILED
                System.out.println("  ruleset " + n + " failed: " + e.getMessage());
            }
            timing.add(String.format("ruleset %d (%d rules): %d ms, $%.5f", n, part.size(),
                    (System.nanoTime() - t0) / 1_000_000, ClaudeClient.spentUsd() - c0));
            if (rs != null) rs.rules().forEach(r -> got.put(r.id(), r));
        }
        double spent = ClaudeClient.spentUsd() - before;

        List<String> failures = new ArrayList<>();
        for (int i = 0; i < cases.size(); i++) {
            CompilerCases.Case c = cases.get(i);
            CompiledRule r = got.get("case-" + i);
            if (r == null) {
                failures.add(c.name() + ": NOT COMPILED");
                continue;
            }
            JsonNode actual = CompiledRuleJson.toJson(r);
            JsonNode want = CompilerCases.canonical(c.expected());
            JsonNode have = CompilerCases.canonical(actual);
            if (!want.equals(have)) {
                failures.add(c.name() + "\n    expected " + want + "\n    actual   " + have + "\n    raw      " + actual);
            }
        }
        System.out.println("=== live compile with " + which + " (CLAUDE_MODEL=" + cfg.claudeModel() + ") ===");
        calls.forEach(t -> System.out.println("  call " + t));
        timing.forEach(t -> System.out.println("  " + t));
        System.out.printf("  Claude spend this run: $%.5f for %d rulesets (%.5f per ruleset)%n", spent,
                timing.size(), spent / timing.size());
        System.out.println("  " + (cases.size() - failures.size()) + "/" + cases.size() + " cases exact");
        failures.forEach(f -> System.out.println("  FAIL " + f));
        if (!claudeReplies.isEmpty()) {
            long prompt = claudeReplies.stream().mapToLong(r -> Math.max(r.cacheReadTokens(), r.cacheWriteTokens())).max().orElse(0);
            long in = Math.round(claudeReplies.stream().mapToLong(LlmClient.Reply::inputTokens).average().orElse(0));
            long out = Math.round(claudeReplies.stream().mapToLong(LlmClient.Reply::outputTokens).average().orElse(0));
            System.out.println("  Estimated cost per ruleset by cache TTL (measured token averages):");
            System.out.println("  " + ClaudeClient.Pricing.of(cfg.claudeModel()).estimate(cfg.claudeModel(), prompt, in, out)
                    .replace("\n", "\n  "));
        }
        assertTrue(failures.isEmpty(), failures.size() + " case(s) mistranslated");
    }

    /** Records latency and token usage of every provider call (failed calls too). */
    private record Recording(LlmClient inner, List<String> log, List<LlmClient.Reply> claudeReplies) implements LlmClient {
        @Override
        public String name() {
            return inner.name();
        }

        @Override
        public boolean available() {
            return inner.available();
        }

        @Override
        public Reply complete(String system, List<Message> messages, java.time.Duration timeout) throws Exception {
            long t0 = System.nanoTime();
            try {
                Reply r = inner.complete(system, messages, timeout);
                if (inner instanceof ClaudeClient) claudeReplies.add(r);
                log.add(String.format("%s %d ms in=%d cacheRead=%d cacheWrite=%d out=%d $%.5f%s", name(), r.millis(),
                        r.inputTokens(), r.cacheReadTokens(), r.cacheWriteTokens(), r.outputTokens(), r.costUsd(),
                        messages.size() > 1 ? " (corrective retry)" : ""));
                return r;
            } catch (Exception e) {
                log.add(String.format("%s FAILED after %d ms: %s", name(), (System.nanoTime() - t0) / 1_000_000, e));
                throw e;
            }
        }
    }

    private static JsonNode ruleset(String version, List<CompilerCases.Case> part) throws Exception {
        List<CompilerCases.Case> all = CompilerCases.load();
        ObjectNode rs = JsonNodeFactory.instance.objectNode();
        rs.put("version", version);
        rs.putObject("default").put("decision", "APPROVE").put("reason", "NONE");
        ArrayNode rules = rs.putArray("rules");
        for (CompilerCases.Case c : part) {
            int idx = all.stream().map(CompilerCases.Case::name).toList().indexOf(c.name());
            rules.addObject().put("id", "case-" + idx).put("priority", idx).put("enabled", true).put("text", c.text());
        }
        return rs;
    }
}
