package com.paystream.reporting.messaging;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicLong;
import org.springframework.stereotype.Component;

/**
 * How far behind the read side is (phase-12 §2.9, P12-7). Records lag comes from Kafka's own
 * consumer metrics ({@code kafka_consumer_fetch_manager_records_lag_max}); these add time:
 *
 * <ul>
 *   <li>{@code paystream_projection_event_age_seconds}: apply time minus the event's {@code
 *       occurred_at}, a histogram;
 *   <li>{@code paystream_projection_last_applied_timestamp_seconds}: when anything was last
 *       applied. With records waiting, a value that stops moving means stuck, not idle.
 * </ul>
 */
@Component
public class ProjectionMetrics {

    private final MeterRegistry meters;
    private final Clock clock;
    private final Timer age;
    private final AtomicLong lastAppliedMillis = new AtomicLong();

    public ProjectionMetrics(MeterRegistry meters, Clock clock) {
        this.meters = meters;
        this.clock = clock;
        this.age =
                Timer.builder("paystream.projection.event.age")
                        .description("Apply time minus the event's occurred_at")
                        .publishPercentileHistogram()
                        .maximumExpectedValue(Duration.ofHours(1))
                        .register(meters);
        Gauge.builder(
                        "paystream.projection.last.applied.timestamp",
                        lastAppliedMillis,
                        millis -> millis.get() / 1000.0)
                .description("When an event was last applied (epoch seconds; 0 = never)")
                .baseUnit("seconds")
                .register(meters);
    }

    public Instant now() {
        return clock.instant();
    }

    void applied(String eventType, Instant occurredAt) {
        Instant now = clock.instant();
        Duration lag = Duration.between(occurredAt, now);
        age.record(lag.isNegative() ? Duration.ZERO : lag); // producers' clocks may run ahead
        lastAppliedMillis.set(now.toEpochMilli());
        meters.counter("paystream.projection.applied", "type", eventType).increment();
    }

    void skipped(String reason) {
        meters.counter("paystream.projection.skipped", "reason", reason).increment();
    }
}
