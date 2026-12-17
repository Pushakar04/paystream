package com.paystream.recon;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;

/**
 * reconciliation-service (Phase 9): checks the others. Reads the acquirer's daily activity files
 * and projections of authorization replies, payment events and ledger events, matches them by
 * acquirer request id and reports every difference it can't explain. It never moves money. Owns
 * {@code recon_db}. Design: docs/phases/phase-09-refunds-reconciliation.md §2.9–§2.13.
 */
@SpringBootApplication
@ConfigurationPropertiesScan
public class ReconciliationServiceApplication {

    public static void main(String[] args) {
        SpringApplication.run(ReconciliationServiceApplication.class, args);
    }
}
