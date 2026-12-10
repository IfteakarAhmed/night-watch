package com.nightwatch.pipeline;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.nightwatch.order.Sequencer;
import com.nightwatch.session.Session;
import com.nightwatch.session.SessionRegistry;
import com.nightwatch.validate.EventValidator;
import com.nightwatch.validate.Json;
import com.nightwatch.validate.ValidationException;

/** Entry point for one /decide body: validate in spec order, then hand to the sequencer. */
public class EventGateway {
    private final SessionRegistry sessions;
    private final Sequencer sequencer;

    public EventGateway(SessionRegistry sessions, Sequencer sequencer) {
        this.sessions = sessions;
        this.sequencer = sequencer;
    }

    public Response handle(String body) {
        long arrived = System.nanoTime();
        try {
            ObjectNode e = Json.parseObject(body);
            String type = EventValidator.envelope(e);
            Session s = sessions.get(e.get("session_id").asText());
            if (s == null && !type.equals("SESSION_START")) throw ValidationException.bad("UNKNOWN_SESSION");
            EventValidator.typeFields(e, type);
            if (s == null) s = sessions.getOrCreate(e);
            EventValidator.accounts(e, type, s.accountIds);
            return sequencer.submit(s, e, type, arrived);
        } catch (ValidationException v) {
            return Response.error(v.status(), v.code());
        }
    }
}
