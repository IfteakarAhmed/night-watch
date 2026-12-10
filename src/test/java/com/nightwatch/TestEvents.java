package com.nightwatch;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.nightwatch.order.Sequencer;
import com.nightwatch.pipeline.EventGateway;
import com.nightwatch.feature.SessionFactResolver;
import com.nightwatch.feature.FactResolverFactory;
import com.nightwatch.pipeline.DecisionPipeline;
import com.nightwatch.rule.RuleEngine;
import com.nightwatch.rule.StubRuleCompiler;
import com.nightwatch.rule.DefaultRuleEngine;
import com.nightwatch.rule.RuleCompiler;
import com.nightwatch.session.SessionRegistry;
import com.nightwatch.validate.Json;

/** Builders for valid test events (edit the returned ObjectNode to break them). */
public final class TestEvents {
    private TestEvents() {}

    public static EventGateway gateway() {
        return gateway(new StubRuleCompiler(), new DefaultRuleEngine(), SessionFactResolver.factory());
    }

    public static EventGateway gateway(RuleEngine engine, FactResolverFactory facts) {
        return gateway(new StubRuleCompiler(), engine, facts);
    }

    public static EventGateway gateway(RuleCompiler compiler, RuleEngine engine, FactResolverFactory facts) {
        return new EventGateway(new SessionRegistry(), new Sequencer(new DecisionPipeline(compiler, engine, facts)));
    }

    public static ObjectNode parse(String s) {
        return Json.parseObject(s);
    }

    public static String ts(int minute) {
        return String.format("2026-12-10T23:%02d:00+06:00", minute);
    }

    public static ObjectNode start(String session, long gapMs) {
        return parse("""
            {"session_id":"%s","seq":1,"type":"SESSION_START","ts":"2026-12-10T22:30:00+06:00",
             "received_at":"2026-12-10T22:30:00+06:00",
             "config":{"night_start":"2026-12-10T22:30:00+06:00","night_end":"2026-12-11T04:00:00+06:00",
               "hold_capacity_per_hour":5,"gap_timeout_ms":%d,
               "accounts":[{"account_id":"A-1","customer_id":"C-1","balance":80000},
                           {"account_id":"A-2","customer_id":"C-2","balance":1000}],
               "rules":{"version":"R-1","default":{"decision":"APPROVE","reason":"NONE"},"rules":[]}}}
            """.formatted(session, gapMs));
    }

    static final String CUSTOMER = """
        {"id":"C-1","segment":"SALARIED","age_band":"26-35","avg_monthly_out":30000,"home_geo":"Rajshahi",
         "account_age_days":1460,"last_active_days":1}""";

    public static ObjectNode login(String session, long seq) {
        return parse("""
            {"session_id":"%s","seq":%d,"type":"LOGIN","ts":"%s","received_at":"%s",
             "customer":%s,"device_id":"D-1","geo":"Dhaka","success":false}
            """.formatted(session, seq, ts((int) seq), ts((int) seq), CUSTOMER));
    }

    public static ObjectNode transfer(String session, long seq) {
        return parse("""
            {"session_id":"%s","seq":%d,"type":"TRANSFER","ts":"%s","received_at":"%s",
             "customer":%s,"account_id":"A-1","amount":15000,"rail":"NPSB","device_id":"D-1","geo":"Dhaka",
             "counterparty":{"account_id":"X-771","bank":"Eastern Bank","name":"Rakib","first_seen":null},
             "memo":"invest bonus"}
            """.formatted(session, seq, ts((int) seq), ts((int) seq), CUSTOMER));
    }

    public static ObjectNode cardTxn(String session, long seq) {
        return parse("""
            {"session_id":"%s","seq":%d,"type":"CARD_TXN","ts":"%s","received_at":"%s",
             "customer":%s,"account_id":"A-1","amount":50,"card_id":"K-1",
             "merchant":{"id":"M-1","category":"GROCERY","country":"BD"},"entry_mode":"ONLINE"}
            """.formatted(session, seq, ts((int) seq), ts((int) seq), CUSTOMER));
    }

    public static ObjectNode verdict(String session, long seq) {
        return parse("""
            {"session_id":"%s","seq":%d,"type":"ANALYST_VERDICT","ts":"%s","received_at":"%s",
             "ref_seq":2,"verdict":"FRAUD"}
            """.formatted(session, seq, ts((int) seq), ts((int) seq)));
    }

    public static ObjectNode beneficiaryAdd(String session, long seq) {
        return parse("""
            {"session_id":"%s","seq":%d,"type":"BENEFICIARY_ADD","ts":"%s","received_at":"%s",
             "customer":%s,"beneficiary":{"account_id":"X-9","bank":"B","name":"N"}}
            """.formatted(session, seq, ts((int) seq), ts((int) seq), CUSTOMER));
    }

    public static ObjectNode sessionEnd(String session, long seq) {
        return parse("""
            {"session_id":"%s","seq":%d,"type":"SESSION_END","ts":"%s","received_at":"%s"}
            """.formatted(session, seq, ts((int) seq), ts((int) seq)));
    }
}
