package com.nightwatch.rule.model;

public record CompiledRule(String id, int priority, boolean enabled, Condition when, Outcome then, boolean stop) {}
