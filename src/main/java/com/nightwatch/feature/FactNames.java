package com.nightwatch.feature;

/** Which fact names are reported in the response "facts" map: built-ins and table features (never event.*). */
public final class FactNames {
    private FactNames() {}

    public static boolean isReported(String name) {
        return BuiltinFacts.NAMES.contains(name) || FeatureCatalog.has(name);
    }
}
