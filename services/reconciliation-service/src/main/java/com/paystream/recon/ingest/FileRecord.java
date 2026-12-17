package com.paystream.recon.ingest;

import java.time.Instant;

/**
 * One line of an activity file: what the bank did with one request. Only the columns reconciliation
 * uses; the others (authorization code, card brand and last 4, decline code, parent request,
 * request hash) are validated for shape and not kept.
 *
 * @param status {@code APPROVED} (authorize), {@code SUCCEEDED} (capture, void, refund) or {@code
 *     DECLINED}
 * @param amount {@code null} when the operation has none (a void)
 */
public record FileRecord(
        String requestId,
        String paymentId,
        String operation,
        String status,
        Long amount,
        String currency,
        String acquirerReference,
        Instant processedAt,
        String authorizationCode,
        String cardBrand,
        String cardLast4,
        String declineCode) {

    /** The bank did it: money or an authorization exists at the bank. */
    public boolean bankSucceeded() {
        return !"DECLINED".equals(status);
    }
}
