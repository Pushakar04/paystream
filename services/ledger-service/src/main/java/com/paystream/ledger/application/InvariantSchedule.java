package com.paystream.ledger.application;

import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.Scheduled;

/**
 * Runs the {@link InvariantChecker} on every instance (read-only, so no coordination needed).
 * Disabled in integration tests, which call the checker directly.
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnBooleanProperty(name = "paystream.ledger.invariants.enabled")
public class InvariantSchedule {

    private static final Logger log = LoggerFactory.getLogger(InvariantSchedule.class);

    private final InvariantChecker checker;
    private final MeterRegistry meters;

    public InvariantSchedule(InvariantChecker checker, MeterRegistry meters) {
        this.checker = checker;
        this.meters = meters;
    }

    @Scheduled(
            fixedDelayString = "${paystream.ledger.invariants.interval}",
            initialDelayString = "${paystream.ledger.invariants.interval}")
    void run() {
        try {
            checker.check();
        } catch (RuntimeException e) { // e.g. DB down: keep the schedule alive, retry next run
            meters.counter("paystream.ledger.invariants.errors").increment();
            log.warn("Ledger invariant check failed; will retry next run", e);
        }
    }
}
