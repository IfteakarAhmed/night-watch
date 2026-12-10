package com.nightwatch.feature;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.Optional;

/** Resolves event.*, built-in facts and f.* features for the current event. Empty = missing. */
public interface FactResolver {
    Optional<JsonNode> get(String factName);
}
