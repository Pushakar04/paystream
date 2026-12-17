package com.paystream.notification.delivery;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.function.DoubleSupplier;

/**
 * When to try again (design §2.6, P10-6): an explicit table, not a formula, because the blueprint's
 * formula and list disagree with each other and with their own total.
 *
 * <p>{@code waits.get(n - 1)} is the wait after attempt {@code n}. With {@code k} waits a delivery
 * gets {@code k + 1} attempts, then it is DEAD. Each wait is stretched or shrunk by a random factor
 * in {@code [1 - jitter, 1 + jitter]}, so the deliveries of an endpoint that comes back are not
 * retried in one synchronized burst.
 */
public final class RetrySchedule {

    private final List<Duration> waits;
    private final double jitter;

    public RetrySchedule(List<Duration> waits, double jitter) {
        if (waits == null || waits.isEmpty()) {
            throw new IllegalArgumentException("retry-schedule needs at least one wait");
        }
        if (waits.stream().anyMatch(w -> w.isNegative() || w.isZero())) {
            throw new IllegalArgumentException("retry-schedule waits must be positive");
        }
        if (jitter < 0 || jitter >= 1) {
            throw new IllegalArgumentException("jitter must be in [0, 1)");
        }
        this.waits = List.copyOf(waits);
        this.jitter = jitter;
    }

    /** Attempts before DEAD: one more than the waits. */
    public int maxAttempts() {
        return waits.size() + 1;
    }

    public List<Duration> waits() {
        return waits;
    }

    /**
     * @param attempt the attempt that just failed (1-based)
     * @param random uniform in [0, 1)
     * @return when to try next, or empty: that was the last attempt (DEAD)
     */
    public Optional<Instant> next(int attempt, Instant failedAt, DoubleSupplier random) {
        if (attempt < 1) {
            throw new IllegalArgumentException("attempt must be >= 1");
        }
        if (attempt > waits.size()) {
            return Optional.empty();
        }
        Duration wait = waits.get(attempt - 1);
        double factor = 1 + jitter * (2 * random.getAsDouble() - 1);
        long millis = Math.max(1, Math.round(wait.toMillis() * factor));
        return Optional.of(failedAt.plusMillis(millis));
    }

    /** The sum of the waits: first attempt to last (without jitter). */
    public Duration span() {
        return waits.stream().reduce(Duration.ZERO, Duration::plus);
    }
}
