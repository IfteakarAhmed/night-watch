package com.nightwatch.rule.compiler;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;

/** Minimal JSON-over-HTTP helper on java.net.http, shared by the provider clients. */
final class Http {
    static final ObjectMapper MAPPER = new ObjectMapper();
    private static final HttpClient CLIENT = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(3))
            .build();

    /** Non-2xx answer from a provider. */
    static final class StatusException extends Exception {
        final int status;
        final String body;

        StatusException(int status, String body) {
            super("HTTP " + status + ": " + (body.length() > 400 ? body.substring(0, 400) : body));
            this.status = status;
            this.body = body;
        }
    }

    private Http() {}

    static JsonNode postJson(String url, Map<String, String> headers, JsonNode body, Duration timeout)
            throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(url))
                .timeout(timeout)
                .header("content-type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(MAPPER.writeValueAsString(body), StandardCharsets.UTF_8));
        headers.forEach(b::header);
        HttpResponse<String> resp = CLIENT.send(b.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (resp.statusCode() / 100 != 2) throw new StatusException(resp.statusCode(), resp.body());
        return MAPPER.readTree(resp.body());
    }
}
