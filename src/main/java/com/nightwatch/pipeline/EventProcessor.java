package com.nightwatch.pipeline;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.nightwatch.session.Session;

/**
 * Processes one valid event in seq order. Called with the session lock held.
 * deadlineNanos (System.nanoTime scale) is the request's total budget: arrival + 7.0 s.
 */
public interface EventProcessor {
    Response process(Session session, ObjectNode event, String type, long deadlineNanos);
}
