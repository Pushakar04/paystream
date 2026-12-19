package com.paystream.reporting.projection;

import com.paystream.common.id.IdPrefix;
import com.paystream.common.id.PublicIds;
import com.paystream.events.EventEnvelope;
import com.paystream.events.EventPayload;
import com.paystream.events.EventType;
import com.paystream.events.ledger.LedgerEntryPostedV1;
import com.paystream.events.payment.CaptureMethod;
import com.paystream.events.payment.CardBrand;
import com.paystream.events.payment.PaymentAuthorizationPendingV1;
import com.paystream.events.payment.PaymentAuthorizedV1;
import com.paystream.events.payment.PaymentCancelledV1;
import com.paystream.events.payment.PaymentCaptureFailedV1;
import com.paystream.events.payment.PaymentCapturePendingV1;
import com.paystream.events.payment.PaymentCaptureUnknownV1;
import com.paystream.events.payment.PaymentCapturedV1;
import com.paystream.events.payment.PaymentCreatedV1;
import com.paystream.events.payment.PaymentDeclinedV1;
import com.paystream.events.payment.PaymentExpiredV1;
import com.paystream.events.payment.PaymentFailedV1;
import com.paystream.events.payment.PaymentMethodType;
import com.paystream.events.payment.PaymentOutcomeUnknownV1;
import com.paystream.events.payment.PaymentStatus;
import com.paystream.events.refund.RefundCreatedV1;
import com.paystream.events.refund.RefundFailedV1;
import com.paystream.events.refund.RefundSucceededV1;
import java.time.Instant;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Event → read-model changes (phase-12 §2.3, §2.6). Pure: no I/O and no clock, so the live consumer
 * and the rebuild (12c) give the same rows, and every rule is a unit or property test.
 *
 * <p>Order independence, field by field (P12-4). Every payment and refund event carries the
 * payment's own version ({@code aggregate_version}, phase-09 §5.2), so:
 *
 * <ul>
 *   <li><b>status</b>: taken from the event with the highest version (the blueprint's {@code
 *       last_event_version} guard). A captured event replayed from the DLT after a refund doesn't
 *       move the status back;
 *   <li><b>failure code</b>: the same rule, with its own version, because not every status event
 *       carries one;
 *   <li><b>refunded amount</b>: the highest running total seen (refunds only grow);
 *   <li><b>fee and net</b>: added per ledger entry (sums commute). Ledger events never touch the
 *       status: their version is the version of the payment event they booked;
 *   <li>every other field is written by one event type only, so arrival order can't change it.
 * </ul>
 *
 * Applying an event twice is <b>not</b> safe here (the sums would double): the archive's dedupe, in
 * the same transaction, makes sure each event is applied once.
 */
public final class Projector {

    /**
     * Every event type on the two source topics. A new version of one of them is dead-lettered
     * (applying nothing would leave the payment wrong), an unknown type is skipped.
     */
    public static final Set<EventType> CONSUMED =
            Set.of(
                    EventType.PAYMENT_CREATED_V1,
                    EventType.PAYMENT_AUTHORIZATION_PENDING_V1,
                    EventType.PAYMENT_AUTHORIZED_V1,
                    EventType.PAYMENT_DECLINED_V1,
                    EventType.PAYMENT_FAILED_V1,
                    EventType.PAYMENT_OUTCOME_UNKNOWN_V1,
                    EventType.PAYMENT_CAPTURE_PENDING_V1,
                    EventType.PAYMENT_CAPTURED_V1,
                    EventType.PAYMENT_CAPTURE_UNKNOWN_V1,
                    EventType.PAYMENT_CAPTURE_FAILED_V1,
                    EventType.PAYMENT_CANCELLED_V1,
                    EventType.PAYMENT_EXPIRED_V1,
                    EventType.REFUND_CREATED_V1,
                    EventType.REFUND_SUCCEEDED_V1,
                    EventType.REFUND_FAILED_V1,
                    EventType.LEDGER_ENTRY_POSTED_V1);

    private Projector() {}

    /** The payment an event is about (all consumed events have the payment as aggregate). */
    public static UUID paymentId(EventEnvelope e) {
        return PublicIds.decode(IdPrefix.PAYMENT, e.aggregateId());
    }

    public static UUID merchantId(EventEnvelope e) {
        return PublicIds.decode(IdPrefix.MERCHANT, e.merchantId());
    }

    /**
     * The row after {@code e}.
     *
     * @param current the row so far, {@code null} if this is the first event of the payment
     * @throws UnprojectableEventException for a value this build can't place (an unknown status or
     *     ledger entry type from a newer producer): dead-letter it and replay after an upgrade
     */
    public static PaymentRow apply(PaymentRow current, EventEnvelope e) {
        PaymentRow base =
                current != null
                        ? current
                        : PaymentRow.empty(
                                paymentId(e),
                                merchantId(e),
                                Boolean.TRUE.equals(e.livemode()),
                                e.occurredAt());
        PaymentRow.Builder r = base.toBuilder();
        if (e.occurredAt().isAfter(r.lastEventAt)) {
            r.lastEventAt = e.occurredAt();
        }
        long version = e.aggregateVersion();
        EventPayload data = e.data();
        switch (data) {
            case PaymentCreatedV1 d -> {
                money(r, d.amount(), d.currency());
                status(r, d.status(), version);
                captureMethod(r, d.captureMethod());
                if (r.paymentMethodType == null) {
                    r.paymentMethodType = methodType(d.paymentMethodType());
                }
                r.createdAt = d.createdAt();
            }
            case PaymentAuthorizationPendingV1 d -> {
                money(r, d.amount(), d.currency());
                status(r, d.status(), version);
                captureMethod(r, d.captureMethod());
            }
            case PaymentAuthorizedV1 d -> {
                money(r, d.amount(), d.currency());
                status(r, d.status(), version);
                captureMethod(r, d.captureMethod());
                r.amountAuthorized = d.amountAuthorized();
                r.cardBrand = d.cardBrand() == null ? null : brand(d.cardBrand());
                r.cardLast4 = d.cardLast4();
                r.authorizedAt = d.authorizedAt();
            }
            case PaymentDeclinedV1 d -> {
                money(r, d.amount(), d.currency());
                status(r, d.status(), version);
                failure(r, d.declineCode(), version);
            }
            case PaymentFailedV1 d -> {
                money(r, d.amount(), d.currency());
                status(r, d.status(), version);
                failure(r, d.failureCode(), version);
            }
            case PaymentOutcomeUnknownV1 d -> {
                money(r, d.amount(), d.currency());
                status(r, d.status(), version);
            }
            case PaymentCapturePendingV1 d -> {
                money(r, d.amount(), d.currency());
                status(r, d.status(), version);
            }
            case PaymentCapturedV1 d -> {
                money(r, d.amount(), d.currency());
                status(r, d.status(), version);
                r.amountCaptured = d.amountCaptured();
                r.capturedAt = d.capturedAt();
            }
            case PaymentCaptureUnknownV1 d -> {
                money(r, d.amount(), d.currency());
                status(r, d.status(), version);
            }
            case PaymentCaptureFailedV1 d -> {
                money(r, d.amount(), d.currency());
                status(r, d.status(), version);
                failure(r, d.failureCode(), version);
            }
            case PaymentCancelledV1 d -> {
                money(r, d.amount(), d.currency());
                status(r, d.status(), version);
            }
            case PaymentExpiredV1 d -> {
                money(r, d.amount(), d.currency());
                status(r, d.status(), version);
            }
            case RefundCreatedV1 d -> {
                // The refund's amount is reserved; the payment's status and totals don't change.
            }
            case RefundSucceededV1 d -> {
                status(r, d.paymentStatus(), version);
                r.amountRefunded = Math.max(r.amountRefunded, d.amountRefunded());
            }
            case RefundFailedV1 d -> {
                // Nothing moved; the reservation is released in payment-service.
            }
            case LedgerEntryPostedV1 d -> {
                if (r.currency == null) {
                    r.currency = d.currency();
                }
                switch (d.entryType()) {
                    case PAYMENT_CAPTURE -> {
                        r.feeAmount += d.fee();
                        r.netAmount += d.net();
                    }
                    case PAYMENT_REFUND -> {
                        r.feeAmount += d.fee();
                        r.netAmount -= d.net();
                    }
                    case UNKNOWN -> throw unknown("ledger entry type", e);
                }
            }
            default -> throw new IllegalArgumentException("not a consumed event: " + e.eventType());
        }
        return r.build();
    }

    /**
     * What {@code e} adds to the stats, in the quarter hour of its business time; empty for events
     * that count nothing (or a ledger entry with no fee).
     */
    public static Optional<StatsDelta> stats(EventEnvelope e) {
        UUID merchant = merchantId(e);
        boolean live = Boolean.TRUE.equals(e.livemode());
        Counts c =
                switch (e.data()) {
                    case PaymentCreatedV1 d -> new Counts(d.currency(), d.createdAt()).created();
                    case PaymentAuthorizedV1 d ->
                            new Counts(d.currency(), d.authorizedAt()).authorized();
                    case PaymentDeclinedV1 d -> new Counts(d.currency(), d.declinedAt()).declined();
                    case PaymentFailedV1 d -> new Counts(d.currency(), d.failedAt()).failed();
                    case PaymentCapturedV1 d ->
                            new Counts(d.currency(), d.capturedAt()).captured(d.amountCaptured());
                    case RefundSucceededV1 d ->
                            new Counts(d.currency(), d.succeededAt()).refunded(d.amount());
                    case LedgerEntryPostedV1 d when d.fee() > 0 ->
                            new Counts(d.currency(), d.effectiveAt()).fee(d.fee());
                    default -> null;
                };
        if (c == null) {
            return Optional.empty();
        }
        return Optional.of(
                new StatsDelta(
                        merchant,
                        live,
                        c.currency,
                        StatsDelta.bucketOf(c.at),
                        c.created,
                        c.authorized,
                        c.declined,
                        c.failed,
                        c.captured,
                        c.capturedAmount,
                        c.refunded,
                        c.refundedAmount,
                        c.fee));
    }

    private static void money(PaymentRow.Builder r, long amount, String currency) {
        if (r.amount == null) {
            r.amount = amount;
        }
        if (r.currency == null) {
            r.currency = currency;
        }
    }

    private static void status(PaymentRow.Builder r, PaymentStatus status, long version) {
        if (r.statusVersion != null && version <= r.statusVersion) {
            return; // an older (or the same) version: a late or replayed event
        }
        if (status == PaymentStatus.UNKNOWN) {
            throw new UnprojectableEventException("a payment status this build doesn't know");
        }
        r.status = status.name();
        r.statusVersion = version;
    }

    private static void failure(PaymentRow.Builder r, String code, long version) {
        if (r.failureVersion == null || version > r.failureVersion) {
            r.failureCode = code;
            r.failureVersion = version;
        }
    }

    private static void captureMethod(PaymentRow.Builder r, CaptureMethod method) {
        if (r.captureMethod == null && method != null && method != CaptureMethod.UNKNOWN) {
            r.captureMethod = method.name();
        }
    }

    private static String methodType(PaymentMethodType type) {
        return type == PaymentMethodType.CARD ? "card" : "unknown";
    }

    private static String brand(CardBrand brand) {
        return switch (brand) {
            case VISA -> "visa";
            case MASTERCARD -> "mastercard";
            case UNKNOWN -> "unknown";
        };
    }

    private static UnprojectableEventException unknown(String what, EventEnvelope e) {
        return new UnprojectableEventException(
                "a " + what + " this build doesn't know in " + e.eventType() + " " + e.eventId());
    }

    /** One event's contribution, before it becomes a {@link StatsDelta}. */
    private static final class Counts {
        final String currency;
        final Instant at;
        int created;
        int authorized;
        int declined;
        int failed;
        int captured;
        long capturedAmount;
        int refunded;
        long refundedAmount;
        long fee;

        Counts(String currency, Instant at) {
            this.currency = currency;
            this.at = at;
        }

        Counts created() {
            created = 1;
            return this;
        }

        Counts authorized() {
            authorized = 1;
            return this;
        }

        Counts declined() {
            declined = 1;
            return this;
        }

        Counts failed() {
            failed = 1;
            return this;
        }

        Counts captured(long amount) {
            captured = 1;
            capturedAmount = amount;
            return this;
        }

        Counts refunded(long amount) {
            refunded = 1;
            refundedAmount = amount;
            return this;
        }

        Counts fee(long amount) {
            fee = amount;
            return this;
        }
    }
}
