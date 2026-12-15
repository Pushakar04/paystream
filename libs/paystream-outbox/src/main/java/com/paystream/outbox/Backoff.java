package com.paystream.outbox;

import java.time.Duration;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.DoubleSupplier;

/**
 * Exponential backoff with "equal jitter": the n-th wait is between half and all of {@code min ×
 * 2ⁿ}, capped at {@code max}. Jitter keeps the relays of many services from hammering a recovering
 * Kafka cluster in lockstep.
 */
final class Backoff {

    private final long minNanos;
    private final long maxNanos;
    private final DoubleSupplier random;
    private int failures;

    Backoff(Duration min, Duration max) {
        this(min, max, () -> ThreadLocalRandom.current().nextDouble());
    }

    Backoff(Duration min, Duration max, DoubleSupplier random) {
        this.minNanos = min.toNanos();
        this.maxNanos = max.toNanos();
        this.random = random;
    }

    Duration next() {
        int exponent = Math.min(failures, 30);
        long cap = Math.min(maxNanos, minNanos << exponent);
        if (cap <= 0) { // overflow guard
            cap = maxNanos;
        }
        failures++;
        long half = cap / 2;
        return Duration.ofNanos(half + (long) (random.getAsDouble() * (cap - half)));
    }

    void reset() {
        failures = 0;
    }
}
