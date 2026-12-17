package com.paystream.recon.infrastructure;

import java.time.Clock;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;

/** The clock, and scheduling for every job (enabled here, unconditionally). */
@Configuration(proxyBeanMethods = false)
@EnableScheduling
class ServiceConfig {

    @Bean
    Clock clock() {
        return Clock.systemUTC();
    }
}
