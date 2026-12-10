package com.nightwatch.rule.compiler;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;

/**
 * Settings of the LLM rule compiler. Values come from the process environment, falling back to a
 * {@code .env} file in the working directory (never committed). Keys are never logged.
 */
public record CompilerConfig(
        String anthropicKey, String geminiKey, String nvidiaKey,
        String claudeModel, String geminiModel, String nvidiaModel,
        String claudeEffort, Duration callTimeout, int rulesPerCall, double claudeBudgetUsd,
        String claudeStrategy, String claudeHaikuModel, boolean warmup) {

    public static CompilerConfig fromEnv() {
        Map<String, String> env = new HashMap<>(readDotEnv(Path.of(".env")));
        env.putAll(System.getenv());
        return new CompilerConfig(
                blankToNull(env.get("ANTHROPIC_API_KEY")),
                blankToNull(env.get("GEMINI_API_KEY")),
                blankToNull(env.get("NVIDIA_API_KEY")),
                env.getOrDefault("CLAUDE_MODEL", "claude-sonnet-5-5"),
                blankToNull(env.get("GEMINI_MODEL")), // null: auto-discover
                blankToNull(env.get("NVIDIA_MODEL")), // null: auto-discover
                // NOT "CLAUDE_EFFORT": Claude Code exports that name with its own session effort (e.g. xhigh)
                blankToNull(env.get("NIGHTWATCH_CLAUDE_EFFORT")), // null: no output_config at all
                Duration.ofMillis(Long.parseLong(env.getOrDefault("COMPILER_TIMEOUT_MS", "5000"))),
                Integer.parseInt(env.getOrDefault("COMPILER_RULES_PER_CALL", "4")),
                Double.parseDouble(env.getOrDefault("CLAUDE_BUDGET_USD", "1.80")),
                env.getOrDefault("CLAUDE_STRATEGY", "sonnet").strip().toLowerCase(java.util.Locale.ROOT),
                env.getOrDefault("CLAUDE_HAIKU_MODEL", "claude-haiku-5-5"),
                Boolean.parseBoolean(env.getOrDefault("CLAUDE_WARMUP", String.valueOf(!onTestClasspath()))));
    }

    /** Warm-up defaults to off when JUnit is on the classpath (unit tests), on in the production jar. */
    private static boolean onTestClasspath() {
        try {
            Class.forName("org.junit.jupiter.api.Test");
            return true;
        } catch (ClassNotFoundException e) {
            return false;
        }
    }

    /** Parses KEY=VALUE lines; ignores blanks, comments and an optional "export " prefix. */
    static Map<String, String> readDotEnv(Path file) {
        Map<String, String> out = new HashMap<>();
        if (!Files.isRegularFile(file)) return out;
        try {
            for (String line : Files.readAllLines(file)) {
                String l = line.strip();
                if (l.isEmpty() || l.startsWith("#")) continue;
                if (l.startsWith("export ")) l = l.substring(7).strip();
                int eq = l.indexOf('=');
                if (eq <= 0) continue;
                String v = l.substring(eq + 1).strip();
                if (v.length() >= 2 && (v.startsWith("\"") && v.endsWith("\"") || v.startsWith("'") && v.endsWith("'"))) {
                    v = v.substring(1, v.length() - 1);
                }
                out.put(l.substring(0, eq).strip(), v);
            }
        } catch (IOException ignored) {
            // no .env: environment only
        }
        return out;
    }

    private static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s.strip();
    }
}
