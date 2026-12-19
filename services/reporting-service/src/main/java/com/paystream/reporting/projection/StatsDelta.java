package com.paystream.reporting.projection;

import java.time.Instant;
import java.util.UUID;

/**
 * What one event adds to one 15-minute bucket of {@code merchant_stats_15m} (phase-12 §2.6). Sums
 * commute, so the stats don't depend on the order events arrive in; the archive's dedupe makes sure
 * each event adds once.
 *
 * @param bucketStart UTC, on a quarter hour, from the business time inside the event
 */
public record StatsDelta(
        UUID merchantId,
        boolean livemode,
        String currency,
        Instant bucketStart,
        int createdCount,
        int authorizedCount,
        int declinedCount,
        int failedCount,
        int capturedCount,
        long capturedAmount,
        int refundedCount,
        long refundedAmount,
        long feeAmount) {

    /** 15 minutes: every UTC offset in use is a multiple of it (P12-3). */
    public static final long BUCKET_SECONDS = 15 * 60;

    public StatsDelta {
        if (bucketStart.getNano() != 0 || bucketStart.getEpochSecond() % BUCKET_SECONDS != 0) {
            throw new IllegalArgumentException("not a 15-minute bucket: " + bucketStart);
        }
    }

    /** The start of the quarter hour (UTC) that contains {@code at}. */
    public static Instant bucketOf(Instant at) {
        long seconds = at.getEpochSecond();
        return Instant.ofEpochSecond(seconds - Math.floorMod(seconds, BUCKET_SECONDS));
    }
}
