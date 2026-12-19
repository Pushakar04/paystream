package com.paystream.reporting.infrastructure;

import com.paystream.events.EventCodec;
import java.time.Clock;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** The clock (event age, archive receive time) and the event codec. */
@Configuration(proxyBeanMethods = false)
class ServiceConfig {

    @Bean
    Clock clock() {
        return Clock.systemUTC();
    }

    /** reporting-service publishes nothing, so no outbox library brings one. */
    @Bean
    EventCodec eventCodec() {
        return new EventCodec();
    }
}
