package com.paystream.recon.run;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Every poll interval: ingest new files; when at least one came in, run (P9-12: runs are scheduled,
 * not requested). Failures are logged and retried at the next poll.
 */
@Component
@ConditionalOnBooleanProperty("paystream.recon.schedule-enabled")
public class ReconScheduler {

    private static final Logger log = LoggerFactory.getLogger(ReconScheduler.class);

    private final Reconciliation reconciliation;

    public ReconScheduler(Reconciliation reconciliation) {
        this.reconciliation = reconciliation;
    }

    @Scheduled(
            initialDelayString = "${paystream.recon.poll-interval}",
            fixedDelayString = "${paystream.recon.poll-interval}")
    void poll() {
        try {
            reconciliation.ingestAndRun();
        } catch (RuntimeException e) {
            log.warn("Reconciliation poll failed; retried at the next poll", e);
        }
    }
}
