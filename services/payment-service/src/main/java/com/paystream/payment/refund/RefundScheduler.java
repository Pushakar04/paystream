package com.paystream.payment.refund;

import com.paystream.payment.domain.RefundStep;
import com.paystream.payment.infrastructure.RefundRepository;
import com.paystream.payment.saga.SagaProperties;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.OptimisticLockingFailureException;

/**
 * Sends due refund inquiries (design §2.3). Never the refund itself (P7-3): an unanswered refund
 * command only counts as overdue ({@code paystream.refunds.overdue}). Safe on any number of
 * instances: each refund is claimed with {@code FOR UPDATE SKIP LOCKED}, one per transaction.
 */
public class RefundScheduler {

    private static final Logger log = LoggerFactory.getLogger(RefundScheduler.class);

    private final RefundProcessor processor;
    private final RefundRepository refunds;
    private final SagaProperties.Scheduler config;
    private final Clock clock;
    private final AtomicLong overdue = new AtomicLong();
    private final AtomicLong stuck = new AtomicLong();

    public RefundScheduler(
            RefundProcessor processor,
            RefundRepository refunds,
            SagaProperties properties,
            Clock clock,
            MeterRegistry meters) {
        this.processor = processor;
        this.refunds = refunds;
        this.config = properties.scheduler();
        this.clock = clock;
        Gauge.builder("paystream.refunds.overdue", overdue, AtomicLong::get)
                .description("Refund commands and inquiries without a reply by their deadline")
                .register(meters);
        Gauge.builder("paystream.refunds.stuck", stuck, AtomicLong::get)
                .description("Refunds whose outcome inquiries gave up; see the runbook")
                .register(meters);
    }

    /** Scheduled entry point: never throws, so the schedule survives a database outage. */
    public void run() {
        try {
            runDue(clock.instant());
            refreshGauges(clock.instant());
        } catch (RuntimeException e) {
            log.warn("Refund scheduler run failed; will retry next run", e);
        }
    }

    /**
     * @return how many refunds were acted on
     */
    public int runDue(Instant now) {
        int acted = 0;
        while (acted < config.batchSize()) {
            try {
                if (!processor.actOnOneDue(now)) {
                    break;
                }
                acted++;
            } catch (OptimisticLockingFailureException e) {
                log.debug("Refund changed concurrently; skipped this run", e);
                break;
            }
        }
        return acted;
    }

    public void refreshGauges(Instant now) {
        overdue.set(refunds.countOverdue(now));
        stuck.set(refunds.countByStep(RefundStep.STUCK));
    }
}
