package com.paystream.payment.idempotency;

/**
 * The response to send, and whether it was replayed (header {@code Idempotency-Replayed}).
 *
 * @param replayed true when this request did no work and the stored response of an earlier one is
 *     returned
 */
public record IdempotentResult(StoredResponse response, boolean replayed) {}
