package com.paystream.payment.application;

import com.paystream.common.error.ErrorCode;
import com.paystream.common.error.PaystreamException;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Refuses new money movements while their events are stuck in the outbox (Phase 11, P11-8).
 *
 * <p>Why: a confirm, a capture or a refund only reaches the bank through an outbox event (P7-13).
 * When Kafka has been unreachable for minutes, accepting another confirm means a 202 for a payment
 * that will sit in AUTHORIZATION_PENDING for as long as the outage lasts, and a bigger backlog to
 * drain afterwards. An honest 503 with {@code Retry-After} lets the merchant decide (retry later,
 * or tell the shopper), and the idempotency key makes the retry safe.
 *
 * <p>What is NOT refused: creating a payment (no bank involved), reads, cancels, and replays of
 * requests already done (the check runs inside the idempotent work, which a replay skips).
 *
 * <p>Every instance measures for itself, every {@code check-interval}: the outbox gauges in the
 * outbox library are computed by the relay leader only. The query reads one row through {@code
 * idx_outbox_pending (published_at, id)}: cheap even with a large backlog. Ages come from the
 * database clock, the same clock that wrote {@code created_at}.
 */
@Component
public class LoadShedder {

    private static final Logger log = LoggerFactory.getLogger(LoadShedder.class);

    /**
     * The first unpublished row in publish order. {@code ORDER BY id LIMIT 1} rather than {@code
     * MIN(created_at)}: the index is {@code (published_at, id)}, so this reads one index entry
     * instead of every pending row (a backlog is exactly when there are many).
     *
     * <p>{@code FORCE INDEX}: left to itself, MySQL sometimes walks the primary key instead (it did
     * in CI), stopping at the first pending row. With 7 days of published rows kept, that first
     * pending row can be millions of rows in. LoadShedderIT checks the plan.
     */
    static final String OLDEST_PENDING_AGE_MICROS =
            """
            SELECT TIMESTAMPDIFF(MICROSECOND, created_at, NOW(6))
              FROM outbox_events FORCE INDEX (idx_outbox_pending)
             WHERE published_at IS NULL
             ORDER BY id
             LIMIT 1
            """;

    private final JdbcTemplate jdbc;
    private final SheddingProperties properties;
    private final MeterRegistry meters;

    /** Seconds; 0 = nothing pending, NaN = not measured (disabled, or the database is down). */
    private volatile double outboxAgeSeconds = Double.NaN;

    public LoadShedder(JdbcTemplate jdbc, SheddingProperties properties, MeterRegistry meters) {
        this.jdbc = jdbc;
        this.properties = properties;
        this.meters = meters;
        Gauge.builder("paystream.shedding.outbox.age", this, s -> s.outboxAgeSeconds)
                .baseUnit("seconds")
                .description("Age of the oldest unpublished outbox event, as this instance sees it")
                .register(meters);
        Gauge.builder("paystream.shedding.active", this, s -> s.shedding() ? 1 : 0)
                .description("1 while this instance refuses confirms, captures and refunds")
                .register(meters);
    }

    /** Scheduled; never throws. A failed check keeps the last answer. */
    @Scheduled(
            fixedDelayString = "${paystream.shedding.check-interval:5s}",
            initialDelayString = "${paystream.shedding.check-interval:5s}")
    public void refresh() {
        if (!properties.enabled()) {
            return;
        }
        try {
            List<Long> ageMicros = jdbc.queryForList(OLDEST_PENDING_AGE_MICROS, Long.class);
            boolean was = shedding();
            outboxAgeSeconds = ageMicros.isEmpty() ? 0 : Math.max(0, ageMicros.get(0)) / 1e6;
            boolean now = shedding();
            if (now != was) {
                if (now) {
                    log.warn(
                            "Outbox stuck for {} s: refusing confirms, captures and refunds",
                            (long) outboxAgeSeconds);
                } else {
                    log.info("Outbox draining again: accepting confirms, captures and refunds");
                }
            }
        } catch (RuntimeException e) {
            log.debug("Outbox age check failed; keeping the last answer", e);
        }
    }

    /** True while new money movements are refused. */
    public boolean shedding() {
        return properties.enabled() && outboxAgeSeconds > properties.outboxAge().toSeconds();
    }

    /**
     * Throws 503 with {@code Retry-After} while the outbox is stuck. Call it first thing in the
     * idempotent work, so a replay of a finished request still gets its answer.
     *
     * @param operation metric tag: confirm, capture, refund
     */
    public void requireAccepting(String operation) {
        if (shedding()) {
            meters.counter("paystream.shedding.rejected", "operation", operation).increment();
            throw PaystreamException.retryLater(
                    ErrorCode.SERVICE_UNAVAILABLE,
                    "Payments can't reach the bank right now. Nothing was done: retry after the"
                            + " Retry-After delay with the same Idempotency-Key.",
                    properties.retryAfter());
        }
    }
}
