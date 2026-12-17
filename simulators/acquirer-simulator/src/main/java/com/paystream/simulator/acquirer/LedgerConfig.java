package com.paystream.simulator.acquirer;

import java.nio.file.Path;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneOffset;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

@Configuration(proxyBeanMethods = false)
@EnableScheduling
class LedgerConfig {

    private static final Logger log = LoggerFactory.getLogger(LedgerConfig.class);

    @Bean
    Clock clock() {
        return Clock.systemUTC();
    }

    /** Absent when {@code simulator.files-dir} is blank: the bank then forgets on restart. */
    @Bean
    ActivityFiles activityFiles(SimulatorProperties properties) {
        return properties.filesDir() == null || properties.filesDir().isBlank()
                ? null
                : new ActivityFiles(Path.of(properties.filesDir()));
    }

    @Bean
    Ledger ledger(
            org.springframework.beans.factory.ObjectProvider<ActivityFiles> files, Clock clock) {
        ActivityFiles f = files.getIfAvailable();
        Ledger ledger = new Ledger(new SecureRandom(), f, clock);
        int restored = ledger.restore();
        log.info(
                f == null
                        ? "No activity files configured: the bank's books live in memory only"
                        : "Restored {} operations from the activity files",
                restored);
        return ledger;
    }

    /** Day close: yesterday's file (and any older one left open) is sealed after midnight UTC. */
    @Bean
    DayClose dayClose(
            org.springframework.beans.factory.ObjectProvider<ActivityFiles> files, Clock clock) {
        return new DayClose(files.getIfAvailable(), clock);
    }

    static final class DayClose {
        private final ActivityFiles files;
        private final Clock clock;

        DayClose(ActivityFiles files, Clock clock) {
            this.files = files;
            this.clock = clock;
        }

        @Scheduled(fixedDelayString = "${simulator.day-close-check:60s}")
        void run() {
            if (files == null) {
                return;
            }
            try {
                files.closeBefore(LocalDate.now(clock.withZone(ZoneOffset.UTC)))
                        .ifPresent(
                                p -> log.info("Closed activity files up to {}", p.getFileName()));
            } catch (RuntimeException e) {
                log.warn("Day close failed; retried next check", e);
            }
        }
    }
}
