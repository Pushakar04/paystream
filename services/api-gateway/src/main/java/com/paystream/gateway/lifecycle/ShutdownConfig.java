package com.paystream.gateway.lifecycle;

import java.time.Duration;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** P11-11 at the edge: readiness DOWN, then keep routing for the drain delay. */
@Configuration(proxyBeanMethods = false)
class ShutdownConfig {

    @Bean
    ShutdownDrain shutdownDrain(@Value("${paystream.shutdown.drain-delay:0s}") Duration delay) {
        return new ShutdownDrain(delay);
    }
}
