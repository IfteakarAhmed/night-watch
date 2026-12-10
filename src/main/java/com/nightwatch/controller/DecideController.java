package com.nightwatch.controller;

import com.nightwatch.pipeline.EventGateway;
import com.nightwatch.pipeline.Response;
import jakarta.servlet.http.HttpServletRequest;
import java.nio.charset.StandardCharsets;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.util.StreamUtils;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Reads the raw body bytes as UTF-8 (JSON is UTF-8, whatever Content-Type says); all parsing and
 * validation happens in EventGateway. Answers are written as UTF-8 bytes.
 */
@RestController
public class DecideController {
    private static final MediaType JSON_UTF8 = new MediaType("application", "json", StandardCharsets.UTF_8);

    private final EventGateway gateway;

    public DecideController(EventGateway gateway) {
        this.gateway = gateway;
    }

    @PostMapping("/decide")
    public ResponseEntity<byte[]> decide(HttpServletRequest request) {
        Response r;
        try {
            String body = new String(StreamUtils.copyToByteArray(request.getInputStream()), StandardCharsets.UTF_8);
            r = gateway.handle(body);
        } catch (Throwable t) {
            r = Response.error(400, "MALFORMED_JSON");
        }
        return ResponseEntity.status(r.status()).contentType(JSON_UTF8).body(r.body().getBytes(StandardCharsets.UTF_8));
    }
}
