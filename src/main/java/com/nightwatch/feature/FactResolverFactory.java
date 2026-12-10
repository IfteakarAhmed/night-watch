package com.nightwatch.feature;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.nightwatch.session.Session;

/** Builds the FactResolver for one event that reaches the rule engine (step 4). */
public interface FactResolverFactory {
    FactResolver create(Session session, ObjectNode event, String type);
}
