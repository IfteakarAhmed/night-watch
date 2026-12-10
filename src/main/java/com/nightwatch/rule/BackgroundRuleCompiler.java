package com.nightwatch.rule;

import com.fasterxml.jackson.databind.JsonNode;
import com.nightwatch.rule.model.CompiledRuleset;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Builds the real compiler on a background thread so startup (and /health) never waits for it.
 * If building fails, every compile goes to the fallback (default-only rules).
 */
public class BackgroundRuleCompiler implements RuleCompiler {
    private static final Logger log = LoggerFactory.getLogger(BackgroundRuleCompiler.class);

    private final CompletableFuture<RuleCompiler> delegate = new CompletableFuture<>();

    public BackgroundRuleCompiler(Supplier<RuleCompiler> factory, RuleCompiler fallback) {
        Thread.ofVirtual().name("compiler-init").start(() -> {
            try {
                RuleCompiler c = factory.get();
                log.info("Rule compiler ready: {}", c.getClass().getSimpleName());
                delegate.complete(c);
            } catch (Throwable t) {
                log.error("Rule compiler could not start, using default-only rules: {}", t.toString());
                delegate.complete(fallback);
            }
        });
    }

    @Override
    public CompletableFuture<CompiledRuleset> compile(JsonNode rulesetJson) {
        return delegate.thenCompose(c -> c.compile(rulesetJson));
    }
}
