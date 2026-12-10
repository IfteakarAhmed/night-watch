package com.nightwatch.controller;

import com.nightwatch.pipeline.EventGateway;
import com.nightwatch.pipeline.Response;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/** Reads the raw body as a String; all parsing and validation happens in EventGateway. */
@RestController
public class DecideController {
    private final EventGateway gateway;

    public DecideController(EventGateway gateway) {
        this.gateway = gateway;
    }

    @PostMapping(value = "/decide", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<String> decide(@RequestBody(required = false) String body) {
        Response r;
        try {
            r = gateway.handle(body);
        } catch (Throwable t) {
            r = Response.error(400, "MALFORMED_JSON");
        }
        return ResponseEntity.status(r.status()).contentType(MediaType.APPLICATION_JSON).body(r.body());
    }
}
