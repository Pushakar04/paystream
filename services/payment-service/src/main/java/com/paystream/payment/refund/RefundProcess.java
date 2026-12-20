package com.paystream.payment.refund;

import com.paystream.common.id.IdPrefix;
import com.paystream.common.id.PublicIds;
import com.paystream.events.EventEnvelope;
import com.paystream.events.EventPayload;
import com.paystream.events.authorization.AcquirerOperation;
import com.paystream.events.authorization.AcquirerRequestIds;
import com.paystream.events.authorization.InquireStatusV1;
import com.paystream.events.authorization.OperationFailedV1;
import com.paystream.events.authorization.OperationFailureCode;
import com.paystream.events.authorization.OperationOutcomeUnknownV1;
import com.paystream.events.authorization.RefundFailedReplyV1;
import com.paystream.events.authorization.RefundPaymentV1;
import com.paystream.events.authorization.RefundSucceededReplyV1;
import com.paystream.events.authorization.Via;
import com.paystream.events.reconciliation.OutcomeResolvedV1;
import com.paystream.events.reconciliation.ResolvedOutcome;
import com.paystream.payment.domain.Payment;
import com.paystream.payment.domain.Refund;
import com.paystream.payment.domain.RefundStatus;
import com.paystream.payment.domain.RefundStep;
import com.paystream.payment.domain.ResolvedVia;
import com.paystream.payment.saga.NextAction;
import com.paystream.payment.saga.PaymentSaga;
import com.paystream.payment.saga.SagaProperties;
import com.paystream.payment.saga.SagaViolationException;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * A refund at the bank, as a pure decision function (Phase 9 design §2.3, P9-3): the {@code
 * PaymentSaga} pattern for a one-step process. No Spring, no database, no clock of its own. It
 * changes the refund's processing state in memory and says what the outcome is and which command to
 * send; {@link RefundProcessor} loads, applies and saves.
 *
 * <pre>
 * REFUND (await) ──refund_succeeded──────────────▶ SUCCEEDED
 *    │ ──never received (P11-4)─▶ REFUND (send try n+1 after 1 s, 2 s, 5 s…, for up to 1 h)
 *    │ ──refund_failed / operation_failed──────▶ FAILED
 *    └─unknown─▶ INQUIRE (2 s, 10 s, 60 s, 5 min) ──found──▶ SUCCEEDED | FAILED
 *                   └─budget spent─▶ STUCK ──the acquirer's file (onResolution)──▶ SUCCEEDED | FAILED
 * </pre>
 *
 * <p>The rules, in order: a reply about another refund is a bug (dead-lettered); a success for a
 * refund we already called FAILED is a discrepancy (money moved); any other reply for an ended
 * refund, or one answering a command the refund no longer waits for, is stale. A refund is never
 * re-sent on a timer (P7-3), and never renumbered (P9-4): only inquiries go again. The one
 * exception is a refund the bank never received (Phase 11, P11-4): it is sent again as a new try,
 * with a new request id ({@link Refund#requestNumber}). A reply about an earlier try is stale,
 * unless it says money moved.
 */
public final class RefundProcess {

    static final String INQUIRY_BUDGET_SPENT = "inquiry_budget_spent";

    /** A bank refusal the file gives without a reason. */
    static final String REFUND_DECLINED = "refund_declined";

    private final SagaProperties properties;

    public RefundProcess(SagaProperties properties) {
        this.properties = properties;
    }

    /** A command to authorization-service; {@code eventId} is the one a reply must answer. */
    public record Command(String eventId, EventPayload data) {}

    public enum Verdict {
        APPLIED,
        /** Answers a command the refund no longer waits for, or the refund already ended. */
        STALE,
        /** The bank refunded a refund Paystream already called FAILED: money moved (§2.3). */
        LATE_SUCCESS
    }

    /** The refund's end, decided from a reply; applied to the payment by the caller. */
    public sealed interface Outcome {}

    public record Succeeded(String acquirerReference, ResolvedVia via) implements Outcome {}

    public record Failed(String failureCode, ResolvedVia via) implements Outcome {}

    /**
     * @param outcome null when the refund goes on (inquiry, stuck) or nothing changes
     */
    public record Decision(Verdict verdict, Outcome outcome) {

        static final Decision STALE = new Decision(Verdict.STALE, null);
        static final Decision LATE = new Decision(Verdict.LATE_SUCCESS, null);
        static final Decision CONTINUES = new Decision(Verdict.APPLIED, null);
    }

    /** The refund was just reserved: send it to the bank (in the creating transaction). */
    public Command start(Payment p, Refund r, String captureRequestId, Instant now) {
        String eventId = newCommandId();
        RefundPaymentV1 data =
                new RefundPaymentV1(
                        p.publicId(),
                        requestId(p.publicId(), r),
                        captureRequestId,
                        r.amount().minorUnits(),
                        r.getCurrency().name());
        r.sent(uuid(eventId), deadline(now), now);
        return new Command(eventId, data);
    }

    public Decision onReply(String paymentId, Refund r, EventEnvelope reply, Instant now) {
        EventPayload data = reply.data();
        String requestId = requestIdOf(data);
        int number = numberOf(requestId);
        if (Refund.sequenceOf(number) != r.getSequence()) {
            throw new SagaViolationException(
                    "Reply about " + requestId + " was routed to refund " + r.publicId());
        }
        if (number != r.requestNumber()) {
            // an earlier try (P11-4): it was never received, so only "money moved" would matter
            return data instanceof RefundSucceededReplyV1 ? Decision.LATE : Decision.STALE;
        }
        if (r.getStatus() != RefundStatus.PENDING) {
            return data instanceof RefundSucceededReplyV1 && r.getStatus() == RefundStatus.FAILED
                    ? Decision.LATE
                    : Decision.STALE;
        }
        if (reply.causationId() == null
                || r.currentCommandId() == null
                || !r.currentCommandId().equals(uuid(reply.causationId()))) {
            return Decision.STALE;
        }
        return switch (data) {
            case RefundSucceededReplyV1 s -> {
                if (s.amountRefunded() != r.amount().minorUnits()
                        || !s.currency().equals(r.getCurrency().name())) {
                    // the bank refunded something else than we asked: never book a guess
                    throw new SagaViolationException(
                            "Refund "
                                    + r.publicId()
                                    + " of "
                                    + r.amount()
                                    + " answered with "
                                    + s.amountRefunded()
                                    + " "
                                    + s.currency());
                }
                yield new Decision(
                        Verdict.APPLIED, new Succeeded(s.acquirerReference(), via(s.via())));
            }
            case RefundFailedReplyV1 f ->
                    new Decision(Verdict.APPLIED, new Failed(f.failureCode(), via(f.via())));
            case OperationFailedV1 f -> {
                if (PaymentSaga.neverReceived(f)
                        && r.step() == RefundStep.REFUND
                        && retry(r, now)) {
                    yield Decision.CONTINUES; // P11-4: the next try is scheduled
                }
                yield new Decision(
                        Verdict.APPLIED,
                        new Failed(
                                PaymentSaga.failureCode(f.failureCode()),
                                r.step() == RefundStep.REFUND
                                        ? ResolvedVia.REQUEST
                                        : ResolvedVia.INQUIRY));
            }
            case OperationOutcomeUnknownV1 u -> {
                unknown(r, u, now);
                yield Decision.CONTINUES;
            }
            default -> throw new SagaViolationException("Not a refund reply: " + data.eventType());
        };
    }

    /**
     * The acquirer's file answered (Phase 9 design §6.3, P9-13). A refund has one bank request for
     * life (P9-4), so a resolution for it applies whenever the refund is still PENDING: sent,
     * inquiring or STUCK. For an ended refund it is stale, unless the bank refunded what we called
     * FAILED (a discrepancy, as for replies). Recorded as {@link ResolvedVia#RECONCILIATION}.
     */
    public Decision onResolution(String paymentId, Refund r, OutcomeResolvedV1 res, Instant now) {
        int number = numberOf(res.acquirerRequestId());
        if (Refund.sequenceOf(number) != r.getSequence()) {
            throw new SagaViolationException(
                    "Resolution of "
                            + res.acquirerRequestId()
                            + " was routed to refund "
                            + r.publicId());
        }
        if (number != r.requestNumber()) { // an earlier, never received try (P11-4)
            return res.outcome() == ResolvedOutcome.SUCCEEDED ? Decision.LATE : Decision.STALE;
        }
        if (r.getStatus() != RefundStatus.PENDING) {
            return res.outcome() == ResolvedOutcome.SUCCEEDED
                            && r.getStatus() == RefundStatus.FAILED
                    ? Decision.LATE
                    : Decision.STALE;
        }
        return switch (res.outcome()) {
            case SUCCEEDED -> {
                if (res.amount() != r.amount().minorUnits()
                        || !r.getCurrency().name().equals(res.currency())) {
                    throw new SagaViolationException( // never book a guess
                            "Refund "
                                    + r.publicId()
                                    + " of "
                                    + r.amount()
                                    + " resolved with "
                                    + res.amount()
                                    + " "
                                    + res.currency());
                }
                yield new Decision(
                        Verdict.APPLIED,
                        new Succeeded(res.acquirerReference(), ResolvedVia.RECONCILIATION));
            }
            case DECLINED ->
                    new Decision(
                            Verdict.APPLIED,
                            new Failed(
                                    res.declineCode() != null ? res.declineCode() : REFUND_DECLINED,
                                    ResolvedVia.RECONCILIATION));
            case NOT_PROCESSED ->
                    new Decision(
                            Verdict.APPLIED,
                            new Failed(
                                    PaymentSaga.failureCode(OperationFailureCode.NOT_PROCESSED),
                                    ResolvedVia.RECONCILIATION));
            case UNKNOWN ->
                    throw new SagaViolationException(
                            "Resolution of "
                                    + res.acquirerRequestId()
                                    + " with an unknown outcome");
        };
    }

    /**
     * The refund's alarm went off: send the next inquiry, or the next try of a refund the bank
     * never received (P11-4). Never a refund whose outcome is unknown (P7-3).
     *
     * @param captureRequestId the capture the refund is of, for a new try
     */
    public Command onDue(Payment p, Refund r, String captureRequestId, Instant now) {
        if (r.step() == RefundStep.REFUND && r.nextAction() == NextAction.SEND) {
            return start(p, r, captureRequestId, now);
        }
        if (r.step() != RefundStep.INQUIRE || r.nextAction() != NextAction.SEND) {
            throw new IllegalStateException(
                    "Refund " + r.publicId() + " has nothing to send (" + r.step() + ")");
        }
        String eventId = newCommandId();
        InquireStatusV1 data =
                new InquireStatusV1(
                        p.publicId(), AcquirerOperation.REFUND, requestId(p.publicId(), r));
        r.inquirySent(uuid(eventId), deadline(now), now);
        return new Command(eventId, data);
    }

    /**
     * P11-4: schedule the next try, unless it would come after {@code refund-retry-for}.
     *
     * @return false when the refund has been retried long enough: it fails, as before Phase 11
     */
    private boolean retry(Refund r, Instant now) {
        Instant at = now.plus(PaymentSaga.neverSentDelay(r.requestTry(), properties));
        if (!at.isBefore(r.getCreatedAt().plus(properties.refundRetryFor()))) {
            return false;
        }
        r.retryAt(at, now);
        return true;
    }

    private void unknown(Refund r, OperationOutcomeUnknownV1 u, Instant now) {
        List<Duration> backoff = properties.inquiryBackoff();
        switch (r.step()) {
            case REFUND -> r.startInquiry(now.plus(backoff.getFirst()), now);
            case INQUIRE -> {
                int spent = r.stepAttempt() - r.inquiryNotSent();
                if (PaymentSaga.neverSent(u)
                        && r.inquiryNotSent() < properties.inquiryNotSent().limit()) {
                    r.inquiryNotSent(now.plus(PaymentSaga.notSentDelay(properties)), now); // P14-11
                } else if (spent < backoff.size()) {
                    r.sendAt(now.plus(backoff.get(spent)), now);
                } else {
                    r.stuck(INQUIRY_BUDGET_SPENT, now);
                }
            }
            case STUCK -> {} // already waiting for a person or the file
        }
    }

    // --- routing -------------------------------------------------------------------------------

    /** Whether a reply is about a refund (design §2.3: one listener, dispatched by operation). */
    public static boolean isRefundReply(EventPayload data) {
        return switch (data) {
            case RefundSucceededReplyV1 s -> true;
            case RefundFailedReplyV1 f -> true;
            case OperationFailedV1 f -> f.operation() == AcquirerOperation.REFUND;
            case OperationOutcomeUnknownV1 u -> u.operation() == AcquirerOperation.REFUND;
            default -> false;
        };
    }

    static String requestIdOf(EventPayload data) {
        return switch (data) {
            case RefundSucceededReplyV1 s -> s.acquirerRequestId();
            case RefundFailedReplyV1 f -> f.acquirerRequestId();
            case OperationFailedV1 f -> f.acquirerRequestId();
            case OperationOutcomeUnknownV1 u -> u.acquirerRequestId();
            default -> throw new SagaViolationException("Not a refund reply: " + data.eventType());
        };
    }

    /**
     * The refund's sequence within its payment (P9-4), from {@code <payment>:refund:<n>} of any of
     * its tries (P11-4).
     */
    static int sequenceOf(String requestId) {
        return Refund.sequenceOf(numberOf(requestId));
    }

    private static int numberOf(String requestId) {
        return Integer.parseInt(requestId.substring(requestId.lastIndexOf(':') + 1));
    }

    /** The bank request id of the refund's current try. */
    public static String requestId(String paymentId, Refund r) {
        return AcquirerRequestIds.of(paymentId, AcquirerOperation.REFUND, r.requestNumber());
    }

    private static ResolvedVia via(Via via) {
        return switch (via) {
            case REQUEST -> ResolvedVia.REQUEST;
            case INQUIRY -> ResolvedVia.INQUIRY;
            case UNKNOWN -> null; // a newer producer's word: the outcome counts, the how is unknown
        };
    }

    private Instant deadline(Instant now) {
        return now.plus(properties.overdueAfter());
    }

    private static String newCommandId() {
        return PublicIds.newId(IdPrefix.EVENT);
    }

    private static UUID uuid(String eventId) {
        return PublicIds.decode(IdPrefix.EVENT, eventId);
    }
}
