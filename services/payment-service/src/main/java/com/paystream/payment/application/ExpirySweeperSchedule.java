package com.paystream.payment.application;

import java.time.Clock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

/**
 * Runs the {@link ExpirySweeper} on every instance. No ShedLock or leader election: row locks
 * already make concurrent runs safe. Disabled in integration tests, which call the sweeper with
 * their own "now".
 */
@Configuration(proxyBeanMethods = false)
@EnableScheduling
@ConditionalOnBooleanProperty(name = "paystream.payments.sweeper.enabled")
public class ExpirySweeperSchedule {

    private static final Logger log = LoggerFactory.getLogger(ExpirySweeperSchedule.class);

    private final ExpirySweeper sweeper;
    private final Clock clock;

    public ExpirySweeperSchedule(ExpirySweeper sweeper, Clock clock) {
        this.sweeper = sweeper;
        this.clock = clock;
    }

    @Scheduled(
            fixedDelayString = "${paystream.payments.sweeper.interval}",
            initialDelayString = "${paystream.payments.sweeper.interval}")
    void run() {
        try {
            sweeper.expireDue(clock.instant());
        } catch (RuntimeException e) { // e.g. DB down: log, keep the schedule alive, retry later
            log.warn("Expiry sweep failed; will retry next run", e);
        }
    }
}
