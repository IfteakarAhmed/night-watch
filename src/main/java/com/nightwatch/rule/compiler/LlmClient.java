package com.nightwatch.rule.compiler;

import java.time.Duration;
import java.util.List;

/** One LLM provider. {@link #complete} blocks until the reply arrives or the timeout passes. */
public interface LlmClient {

    /** A chat turn: role is "user" or "assistant". */
    record Message(String role, String text) {}

    /** The text the model returned plus what the call cost. */
    record Reply(String text, double costUsd, long inputTokens, long outputTokens,
                 long cacheReadTokens, long cacheWriteTokens, long millis) {}

    String name();

    /** False when the key is missing or the budget is spent: the compiler skips this provider. */
    boolean available();

    Reply complete(String system, List<Message> messages, Duration timeout) throws Exception;

    /** Whether an invalid answer gets one corrective retry on this same client before moving on. */
    default boolean correctiveRetry() {
        return true;
    }
}
