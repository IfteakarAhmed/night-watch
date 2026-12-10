package com.nightwatch.session;

import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.stereotype.Component;

/** session_id -> Session. Sessions are fully isolated. */
@Component
public class SessionRegistry {
    private final ConcurrentHashMap<String, Session> sessions = new ConcurrentHashMap<>();

    public Session get(String id) {
        return sessions.get(id);
    }

    /** Returns the existing session, or atomically creates one from this SESSION_START. */
    public Session getOrCreate(ObjectNode sessionStart) {
        return sessions.computeIfAbsent(sessionStart.get("session_id").asText(), k -> new Session(sessionStart));
    }
}
