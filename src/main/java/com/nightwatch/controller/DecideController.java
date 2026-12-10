package com.nightwatch.controller;

import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/** Reads the raw body as a String (validation does its own parsing). Plain ACK until the pipeline exists. */
@RestController
public class DecideController {
    static final String ACK =
            "{\"decision\":\"ACK\",\"reason_codes\":[\"NONE\"],\"matched_rules\":[],\"actions\":[]}";

    @PostMapping(value = "/decide", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<String> decide(@RequestBody(required = false) String body) {
        return ResponseEntity.ok(ACK);
    }
}
