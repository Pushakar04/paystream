package com.paystream.authorization.application;

import com.paystream.events.authorization.AcquirerOperation;
import com.paystream.events.authorization.Via;
import java.time.Duration;
import java.util.Objects;

/**
 * One row of {@code authorization_attempts}: one money operation at the acquirer.
 *
 * @param age time since {@code first_sent_at}, by the database clock
 */
public record Attempt(
        String acquirerRequestId,
        AcquirerOperation operation,
        Long amount,
        String currency,
        AttemptStatus status,
        String outcomeCode,
        Long resultAmount,
        String acquirerReference,
        String authorizationCode,
        String cardBrand,
        String cardLast4,
        Via resolvedVia,
        Duration age) {

    /**
     * Whether a redelivered command asks for the same operation. The same request id for different
     * money is a bug upstream: replying from this row would answer a question nobody asked.
     */
    public boolean sameRequestAs(NewAttempt other) {
        return operation == other.operation()
                && Objects.equals(amount, other.amount())
                && Objects.equals(currency, other.currency());
    }
}
