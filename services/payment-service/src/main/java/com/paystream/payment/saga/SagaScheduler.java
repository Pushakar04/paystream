package com.paystream.payment.saga;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.OptimisticLockingFailureException;

/**
 * Sends the commands that are delayed by design (design §2.4, §2.10): the next inquiry and the next
 * void retry. Never a resend of an AUTHORIZE or CAPTURE on a timer (P7-3): an overdue command is
 * only counted ({@code paystream.saga.overdue}).
 *
 * <p>Safe on any number of instances: each saga is claimed with {@code FOR UPDATE SKIP LOCKED}, one
 * per transaction.
 */
public class SagaScheduler {

    private static final Logger log = LoggerFactory.getLogger(SagaScheduler.class);

    private final SagaService service;
    private final SagaRepository sagas;
    private final SagaProperties.Scheduler config;
    private final Clock clock;
    private final AtomicLong overdue = new AtomicLong();
    private final AtomicLong stuck = new AtomicLong();

    public SagaScheduler(
            SagaService service,
            SagaRepository sagas,
            SagaProperties properties,
            Clock clock,
            MeterRegistry meters) {
        this.service = service;
        this.sagas = sagas;
        this.config = properties.scheduler();
        this.clock = clock;
        Gauge.builder("paystream.saga.overdue", overdue, AtomicLong::get)
                .description("Sagas whose command has had no reply by its deadline")
                .register(meters);
        Gauge.builder("paystream.saga.stuck", stuck, AtomicLong::get)
                .description("Sagas that stopped acting on their own; see the runbook")
                .register(meters);
    }

    /** Scheduled entry point: never throws, so the schedule survives a database outage. */
    public void run() {
        try {
            runDue(clock.instant());
            refreshGauges(clock.instant());
        } catch (RuntimeException e) {
            log.warn("Saga scheduler run failed; will retry next run", e);
        }
    }

    /**
     * @return how many sagas were acted on
     */
    public int runDue(Instant now) {
        int acted = 0;
        while (acted < config.batchSize()) {
            try {
                if (!service.actOnOneDue(now)) {
                    break;
                }
                acted++;
            } catch (OptimisticLockingFailureException e) {
                // A reply changed the saga meanwhile: its decision stands; look again next run.
                log.debug("Saga changed concurrently; skipped this run", e);
                break;
            }
        }
        return acted;
    }

    void refreshGauges(Instant now) {
        overdue.set(sagas.countOverdue(now));
        stuck.set(sagas.countByStatus(SagaStatus.STUCK));
    }
}
