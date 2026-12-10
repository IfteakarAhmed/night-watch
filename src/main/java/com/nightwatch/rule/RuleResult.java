package com.nightwatch.rule;

import com.fasterxml.jackson.databind.JsonNode;
import com.nightwatch.rule.model.Decision;
import java.util.List;
import java.util.Map;

/** factsMap: every feature/built-in read by any enabled rule; missing values are JSON null. */
public record RuleResult(Decision decision, List<String> reasonCodes, List<String> matchedRules,
                         boolean freeze, Map<String, JsonNode> factsMap) {}
