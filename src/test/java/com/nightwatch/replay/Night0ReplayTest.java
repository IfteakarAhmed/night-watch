package com.nightwatch.replay;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.nightwatch.TestEvents;
import com.nightwatch.feature.SessionFactResolver;
import com.nightwatch.rule.DefaultRuleEngine;
import com.nightwatch.validate.Json;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** Night 0 with the compiled R-1/R-2 rules of Rule Language §1.7 injected (test only). */
class Night0ReplayTest {
    @Test
    void night0MatchesExactly() throws Exception {
        Map<String, JsonNode> compiled = new HashMap<>();
        JsonNode arr = Json.MAPPER.readTree(Files.readString(Path.of("src/test/resources/night0_compiled.json")));
        for (JsonNode r : arr) compiled.put(r.get("id").asText(), r);
        var gw = TestEvents.gateway(new FixedRuleCompiler(compiled), new DefaultRuleEngine(), SessionFactResolver.factory());
        List<String> problems = NightReplay.run(gw, Path.of("docs/Night_Watch_Night_0.json"));
        assertTrue(problems.isEmpty(), String.join("\n", problems));
    }
}
