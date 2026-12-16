package com.paystream.ledger.infrastructure;

import java.time.Clock;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
class ServiceConfig {

    @Bean
    Clock clock() {
        return Clock.systemUTC();
    }
}
