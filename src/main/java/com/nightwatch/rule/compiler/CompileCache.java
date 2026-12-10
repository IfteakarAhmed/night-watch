package com.nightwatch.rule.compiler;

import com.nightwatch.rule.model.Condition;
import com.nightwatch.rule.model.Outcome;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Compiled texts by sha256(text), shared by every session of the process: the same text compiles once
 * and always gives the same rule. A failed compile is removed so a later ruleset can try again.
 */
final class CompileCache {

    /** The part of a rule that comes from its text (id, priority and enabled come from the JSON). */
    record CompiledText(Condition when, Outcome then, boolean stop) {}

    private final ConcurrentHashMap<String, CompletableFuture<CompiledText>> map = new ConcurrentHashMap<>();

    /** Returns the existing future for this hash, or null after installing {@code mine} (the caller must complete it). */
    CompletableFuture<CompiledText> claim(String hash, CompletableFuture<CompiledText> mine) {
        return map.putIfAbsent(hash, mine);
    }

    void forget(String hash, CompletableFuture<CompiledText> f) {
        map.remove(hash, f);
    }

    int size() {
        return map.size();
    }

    static String sha256(String text) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
