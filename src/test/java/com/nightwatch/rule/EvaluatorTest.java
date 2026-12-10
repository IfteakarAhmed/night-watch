package com.nightwatch.rule;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.nightwatch.feature.FactResolver;
import com.nightwatch.rule.model.CompiledRuleJson;
import com.nightwatch.validate.Json;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class EvaluatorTest {
    /** Facts from a JSON object; names absent from it are missing. */
    static FactResolver facts(String json) {
        JsonNode o = Json.parseObject(json);
        return name -> Optional.ofNullable(o.get(name));
    }

    static boolean eval(String cond, String facts) {
        return Evaluator.eval(CompiledRuleJson.parseCondition(Json.parseObject(cond)), facts(facts));
    }

    static String leaf(String fact, String op, String value) {
        return "{\"fact\":\"" + fact + "\",\"op\":\"" + op + "\",\"value\":" + value + "}";
    }

    @Test
    void booleanIsNotNumber() {
        String f = "{\"counterparty.is_new\":true}";
        assertFalse(eval(leaf("counterparty.is_new", "eq", "1"), f));
        assertFalse(eval(leaf("counterparty.is_new", "neq", "1"), f), "type mismatch is false for neq too");
        assertTrue(eval(leaf("counterparty.is_new", "eq", "true"), f));
        assertFalse(eval(leaf("counterparty.is_new", "gte", "0"), f));
        assertFalse(eval(leaf("counterparty.is_new", "in", "[1, \"true\"]"), f));
    }

    @Test
    void stringVersusNumber() {
        String f = "{\"event.amount\":7000}";
        assertFalse(eval(leaf("event.amount", "eq", "\"7000\""), f));
        assertFalse(eval(leaf("event.amount", "neq", "\"7000\""), f));
        assertTrue(eval(leaf("event.amount", "eq", "7000"), f));
        assertFalse(eval(leaf("event.amount", "gt", "\"6000\""), f));
        assertTrue(eval(leaf("event.amount", "not_in", "[\"7000\"]"), f), "different-type element never equals");
        assertFalse(eval(leaf("event.amount", "in", "[\"7000\"]"), f));
        assertFalse(eval(leaf("event.amount", "contains_any", "[\"70\"]"), f), "contains_any needs a string");
        String s = "{\"event.memo\":\"7000\"}";
        assertFalse(eval(leaf("event.memo", "gte", "7000"), s));
        assertTrue(eval(leaf("event.memo", "eq", "\"7000\""), s));
    }

    @Test
    void numericBoundaries() {
        String f = "{\"f.out_count_10m\":1,\"big\":12345678901234567890}";
        assertTrue(eval(leaf("f.out_count_10m", "gte", "1"), f));
        assertFalse(eval(leaf("f.out_count_10m", "gt", "1"), f));
        assertTrue(eval(leaf("f.out_count_10m", "lte", "1"), f));
        assertFalse(eval(leaf("f.out_count_10m", "lt", "1"), f));
        assertTrue(eval(leaf("big", "gt", "12345678901234567889"), f));
        assertTrue(eval(leaf("f.out_count_10m", "gt", "-5"), f));
    }

    @Test
    void missingIsFalseForEveryOpExceptIsMissing() {
        String none = "{\"nul\":null}";
        for (String op : new String[] {"eq", "neq", "gt", "gte", "lt", "lte"}) {
            assertFalse(eval(leaf("f.x", op, "1"), none), op);
            assertFalse(eval(leaf("nul", op, "1"), none), op + " on null");
        }
        assertFalse(eval(leaf("f.x", "in", "[]"), none));
        assertFalse(eval(leaf("f.x", "not_in", "[]"), none));
        assertFalse(eval(leaf("f.x", "not_in", "[1]"), none));
        assertFalse(eval(leaf("f.x", "contains_any", "[\"\"]"), none));
        assertTrue(eval("{\"fact\":\"f.x\",\"op\":\"is_missing\"}", none));
        assertTrue(eval(leaf("nul", "is_missing", "null"), none));
        assertFalse(eval(leaf("event.memo", "is_missing", "null"), "{\"event.memo\":\"\"}"), "\"\" is present");
        assertTrue(eval("{\"not\":" + leaf("f.x", "neq", "1") + "}", none), "not(neq on missing) is true");
        assertTrue(eval("{\"not\":" + leaf("f.x", "not_in", "[1]") + "}", none));
    }

    @Test
    void inAndNotIn() {
        String f = "{\"event.rail\":\"RTGS\"}";
        assertTrue(eval(leaf("event.rail", "in", "[\"NPSB\",\"RTGS\"]"), f));
        assertFalse(eval(leaf("event.rail", "in", "[\"rtgs\"]"), f));
        assertFalse(eval(leaf("event.rail", "in", "[]"), f));
        assertTrue(eval(leaf("event.rail", "not_in", "[]"), f));
        assertTrue(eval(leaf("event.rail", "not_in", "[\"BD\"]"), f));
        assertFalse(eval(leaf("event.rail", "not_in", "[\"RTGS\"]"), f));
    }

    @Test
    void containsAnyNfcLowercaseBangla() {
        // "টাকা" in NFC vs a decomposed form; plus case folding of Latin text
        String nfc = "বিকাশ টাকা";            // "বিকাশ টাকা"
        String memo = "{\"event.memo\":\"Send " + nfc + " URGENT\"}";
        assertTrue(eval(leaf("event.memo", "contains_any", "[\"urgent\"]"), memo));
        assertTrue(eval(leaf("event.memo", "contains_any", "[\"zzz\",\"টাকা\"]"), memo));
        assertFalse(eval(leaf("event.memo", "contains_any", "[\"cash\"]"), memo));
        assertFalse(eval(leaf("event.memo", "contains_any", "[]"), memo));
        assertTrue(eval(leaf("event.memo", "contains_any", "[\"\"]"), memo), "empty element matches any present string");
        // NFC: precomposed "é" in the fact vs "e"+combining acute in the value
        assertTrue(eval(leaf("event.memo", "contains_any", "[\"CAFé\"]"), "{\"event.memo\":\"my café\"}"));
        // Bangla: U+09DC is a composition exclusion, NFC turns it into U+09A1 U+09BC; both sides normalize alike
        assertTrue(eval(leaf("event.memo", "contains_any", "[\"\u09DC\"]"), "{\"event.memo\":\"x\u09A1\u09BCy\"}"));
    }

    @Test
    void groups() {
        String f = "{\"a\":1}";
        assertTrue(eval("{\"all\":[]}", f));
        assertFalse(eval("{\"any\":[]}", f));
        assertTrue(eval("{\"not\":{\"any\":[]}}", f));
        assertTrue(eval("{\"any\":[" + leaf("a", "eq", "2") + "," + leaf("a", "eq", "1") + "]}", f));
        assertFalse(eval("{\"all\":[" + leaf("a", "eq", "2") + "," + leaf("a", "eq", "1") + "]}", f));
    }

    @Test
    void unknownOperatorIsFalse() {
        assertFalse(eval(leaf("a", "between", "[1,2]"), "{\"a\":1}"));
    }
}
