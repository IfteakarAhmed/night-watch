package com.nightwatch.pipeline;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.nightwatch.session.Session;
import com.nightwatch.validate.EventValidator;

/** Temporary: plain ACK for non-money events, APPROVE placeholder for money events. */
public class PlaceholderPipeline implements EventProcessor {
    @Override
    public Response process(Session session, ObjectNode event, String type) {
        if (!EventValidator.isMoney(type)) return Response.ack();
        return new Response(200, "{\"decision\":\"APPROVE\",\"reason_codes\":[\"NONE\"],\"matched_rules\":[],"
                + "\"actions\":[],\"balance_after\":0,\"facts\":{},\"explanation\":\"placeholder\"}");
    }
}
