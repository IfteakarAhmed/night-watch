package com.nightwatch.rule.model;

/** What a rule does when it matches. {@code reason} is a fraud family or NONE. */
public record Outcome(Decision decision, String reason, boolean freeze) {}
