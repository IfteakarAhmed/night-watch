package com.nightwatch.pipeline;

import com.nightwatch.feature.SessionFactResolver;
import com.nightwatch.feature.FactResolverFactory;
import com.nightwatch.order.Sequencer;
import com.nightwatch.rule.RuleCompiler;
import com.nightwatch.rule.RuleEngine;
import com.nightwatch.rule.StubRuleCompiler;
import com.nightwatch.rule.DefaultRuleEngine;
import com.nightwatch.session.SessionRegistry;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class PipelineConfig {
    @Bean
    @ConditionalOnMissingBean
    RuleCompiler ruleCompiler() {
        return new StubRuleCompiler();
    }

    @Bean
    @ConditionalOnMissingBean
    RuleEngine ruleEngine() {
        return new DefaultRuleEngine();
    }

    @Bean
    @ConditionalOnMissingBean
    FactResolverFactory factResolverFactory() {
        return SessionFactResolver.factory();
    }

    @Bean
    EventProcessor eventProcessor(RuleCompiler compiler, RuleEngine engine, FactResolverFactory facts) {
        return new DecisionPipeline(compiler, engine, facts);
    }

    @Bean
    Sequencer sequencer(EventProcessor processor) {
        return new Sequencer(processor);
    }

    @Bean
    EventGateway eventGateway(SessionRegistry sessions, Sequencer sequencer) {
        return new EventGateway(sessions, sequencer);
    }
}
