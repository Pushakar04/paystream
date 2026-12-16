package com.paystream.payment.saga;

import com.paystream.payment.domain.Currency;
import com.paystream.payment.domain.Payment;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

/**
 * One status transition the saga decided on. Each becomes one {@link Payment} method call, one
 * status-history row and one {@code payment.*} event (P7-7).
 */
public sealed interface PaymentChange {

    record Authorized(Payment.Authorization authorization) implements PaymentChange {}

    record Declined(String code) implements PaymentChange {}

    record Failed(String code) implements PaymentChange {}

    record OutcomeUnknown() implements PaymentChange {}

    record CapturePending(long amount) implements PaymentChange {}

    record Captured(long amount, Currency currency) implements PaymentChange {}

    record CaptureUnknown(long amount) implements PaymentChange {}

    record CaptureFailed(long amount, String code) implements PaymentChange {}

    /** AUTOMATIC capture failed: Paystream cancels the payment; a void follows (P7-7). */
    record CancelledAfterCaptureFailure() implements PaymentChange {}

    /** The one mapping from a decided change to the payment's own method. */
    static void applyTo(
            Payment p, PaymentChange change, Instant now, Duration validity, UUID causation) {
        switch (change) {
            case Authorized a -> p.authorized(a.authorization(), now, validity, causation);
            case Declined c -> p.declined(c.code(), now, causation);
            case Failed c -> p.failed(c.code(), now, causation);
            case OutcomeUnknown u -> p.outcomeUnknown(now, causation);
            case CapturePending c -> p.capturePending(c.amount(), now, causation);
            case Captured c -> p.captured(c.amount(), c.currency(), now, causation);
            case CaptureUnknown c -> p.captureUnknown(now, causation);
            case CaptureFailed c -> p.captureFailed(c.code(), now, causation);
            case CancelledAfterCaptureFailure c -> p.cancelAfterCaptureFailure(now, causation);
        }
    }
}
