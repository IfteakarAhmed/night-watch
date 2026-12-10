package com.nightwatch.pipeline;

/** One HTTP answer: status + JSON body. */
public record Response(int status, String body) {
    public static final String PLAIN_ACK =
            "{\"decision\":\"ACK\",\"reason_codes\":[\"NONE\"],\"matched_rules\":[],\"actions\":[]}";

    public static Response ack() {
        return new Response(200, PLAIN_ACK);
    }

    public static Response error(int status, String code) {
        return new Response(status, "{\"error\":\"" + code + "\"}");
    }
}
