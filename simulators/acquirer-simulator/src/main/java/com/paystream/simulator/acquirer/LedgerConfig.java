package com.paystream.simulator.acquirer;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
class LedgerConfig {

    @Bean
    Ledger ledger() {
        return new Ledger();
    }
}
