package com.paystream.reporting;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;

/**
 * reporting-service (Phase 12): the read side of CQRS. Builds a payment history and per-merchant
 * summaries from {@code payment.events} and {@code ledger.events}, keeps every event it applied in
 * an archive it can rebuild from, and never changes anything outside {@code reporting_db}. Design:
 * docs/phases/phase-12-cqrs-reporting.md.
 */
@SpringBootApplication
@ConfigurationPropertiesScan
public class ReportingServiceApplication {

    public static void main(String[] args) {
        SpringApplication.run(ReportingServiceApplication.class, args);
    }
}
