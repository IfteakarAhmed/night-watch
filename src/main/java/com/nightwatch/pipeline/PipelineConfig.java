package com.nightwatch.pipeline;

import com.nightwatch.order.Sequencer;
import com.nightwatch.session.SessionRegistry;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class PipelineConfig {
    @Bean
    EventProcessor eventProcessor() {
        return new PlaceholderPipeline();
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
