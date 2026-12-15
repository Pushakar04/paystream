package com.paystream.outbox;

/**
 * @param oldestAgeSeconds age of the oldest pending row, 0 when there is none
 */
public record PendingStats(long pending, double oldestAgeSeconds, int maxAttempts) {

    static final PendingStats UNKNOWN = new PendingStats(-1, Double.NaN, -1);
}
