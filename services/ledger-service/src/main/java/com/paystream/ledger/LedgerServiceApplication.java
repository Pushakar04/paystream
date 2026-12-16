package com.paystream.ledger;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;

/**
 * ledger-service (Phase 8): Paystream's books. Turns money movements into immutable, double-entry
 * journal entries and keeps merchants' balances. Owns {@code ledger_db}. Design:
 * docs/phases/phase-08-ledger.md.
 */
@SpringBootApplication
@ConfigurationPropertiesScan
public class LedgerServiceApplication {

    public static void main(String[] args) {
        SpringApplication.run(LedgerServiceApplication.class, args);
    }
}
