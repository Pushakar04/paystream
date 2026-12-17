package com.paystream.notification.delivery;

import java.time.Duration;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

/**
 * A best-effort nudge from the consumer to the scheduler (design §2.5, latency): new deliveries are
 * due at once, so after a fan-out commits the scheduler runs now instead of at its next poll.
 * Losing a wake-up costs at most one poll interval; nothing depends on it for correctness.
 */
public class DeliveryWake {

    private final Semaphore signal = new Semaphore(0);

    public void wake() {
        if (signal.availablePermits() == 0) {
            signal.release();
        }
    }

    /** Waits up to {@code max} for a wake-up; returns early if one arrives. */
    void await(Duration max) throws InterruptedException {
        if (signal.tryAcquire(max.toMillis(), TimeUnit.MILLISECONDS)) {
            signal.drainPermits();
        }
    }
}
