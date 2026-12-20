package com.paystream.payment.saga;

import com.paystream.common.id.IdPrefix;
import com.paystream.common.id.PublicIds;
import com.paystream.events.EventEnvelope;
import com.paystream.events.EventPayload;
import com.paystream.events.authorization.AcquirerOperation;
import com.paystream.events.authorization.AcquirerRequestIds;
import com.paystream.events.authorization.AuthorizationApprovedV1;
import com.paystream.events.authorization.AuthorizationDeclinedV1;
import com.paystream.events.authorization.CaptureFailedV1;
import com.paystream.events.authorization.CaptureSucceededV1;
import com.paystream.events.authorization.OperationFailedV1;
import com.paystream.events.authorization.OperationFailureCode;
import com.paystream.events.authorization.OperationOutcomeUnknownV1;
import com.paystream.events.authorization.UnknownOutcomeReason;
import com.paystream.events.authorization.VoidSucceededV1;
import com.paystream.payment.domain.CaptureMethod;
import com.paystream.payment.domain.Currency;
import com.paystream.payment.domain.Payment;
import com.paystream.payment.domain.PaymentStatus;
import com.paystream.payment.saga.PaymentChange.Authorized;
import com.paystream.payment.saga.PaymentChange.CancelledAfterCaptureFailure;
import com.paystream.payment.saga.PaymentChange.CaptureFailed;
import com.paystream.payment.saga.PaymentChange.CapturePending;
import com.paystream.payment.saga.PaymentChange.CaptureUnknown;
import com.paystream.payment.saga.PaymentChange.Captured;
import com.paystream.payment.saga.PaymentChange.Declined;
import com.paystream.payment.saga.PaymentChange.Failed;
import com.paystream.payment.saga.PaymentChange.OutcomeUnknown;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

/**
 * The payment saga as a pure decision function (design §2.2, P7-1): no Spring, no database, no
 * clock of its own. Given the payment, the saga and a reply (or a due alarm), it changes the saga
 * in memory and returns the payment transitions and the command to send. {@code SagaService} loads,
 * calls and saves.
 *
 * <p>The rules, in the order they are applied to a reply:
 *
 * <ol>
 *   <li><b>Correlation (§2.8).</b> A reply whose {@code causation_id} is not the saga's current
 *       command is stale: ignored. The inbox already dropped exact duplicates.
 *   <li><b>Same operation.</b> A current reply about another {@code acquirer_request_id} is a bug:
 *       {@link SagaViolationException}, dead-lettered.
 *   <li><b>The step decides (§2.2).</b> Unknown → inquire with backoff, never resend (P7-3, P7-5);
 *       a capture the acquirer never received → tried again as {@code capture:n+1} while the
 *       authorization holds (Phase 11, P11-4); any other failed automatic capture → cancel and void
 *       (P7-7); a void is retried until it succeeds (P7-6).
 * </ol>
 */
public final class PaymentSaga {

    /** {@code payments.failure_code} for an operation the acquirer never processed (§6.2). */
    static final String NOT_PROCESSED = "acquirer_not_processed";

    static final String INQUIRY_BUDGET_SPENT = "inquiry_budget_spent";
    static final String VOID_REJECTED = "void_rejected";

    private final SagaProperties properties;

    public PaymentSaga(SagaProperties properties) {
        this.properties = properties;
    }

    /** The saga of a payment the merchant just confirmed (in the confirm transaction). */
    public record Start(SagaInstance saga, SagaCommand command) {}

    public Start start(Payment p, Instant now) {
        SagaInstance s = SagaInstance.forPayment(p.getId(), now);
        String key = authorizationKey(p);
        SagaCommand command = new SagaCommand.Authorize(newCommandId(), key);
        s.begin(SagaStep.AUTHORIZE, key, uuid(command.eventId()), deadline(now), now);
        return new Start(s, command);
    }

    public Decision onReply(Payment p, SagaInstance s, EventEnvelope reply, Instant now) {
        Decision late = lateSuccess(p, s, reply.data(), now);
        if (late != null) {
            return late;
        }
        if (reply.causationId() == null
                || s.currentCommandId() == null
                || !s.currentCommandId().equals(uuid(reply.causationId()))) {
            return Decision.stale();
        }
        EventPayload data = reply.data();
        checkSameOperation(s, data);
        return dispatch(p, s, data, now);
    }

    /**
     * The acquirer's file answered (Phase 9 design §2.11, P9-13): {@code answer} is the reply the
     * resolution stands for, built by {@code Resolutions}. Treated exactly like an inquiry's
     * answer, with one difference: it answers no command, so it is correlated by <b>request id</b>
     * instead of causation. It applies only while the saga still waits for the outcome of that
     * operation (its step is that operation's, or the inquiry about it), running or STUCK; any
     * other resolution is stale. A late success is handled first, as for replies (F7-m).
     */
    public Decision onResolution(Payment p, SagaInstance s, EventPayload answer, Instant now) {
        Decision late = lateSuccess(p, s, answer, now);
        if (late != null) {
            return late;
        }
        boolean waiting =
                (s.status() == SagaStatus.RUNNING || s.status() == SagaStatus.STUCK)
                        && switch (s.step()) {
                            case AUTHORIZE, CAPTURE, VOID, INQUIRE -> true;
                            case WAITING, DONE -> false;
                        }
                        && requestIdOf(answer).equals(s.operationKey());
        return waiting ? dispatch(p, s, answer, now) : Decision.stale();
    }

    private Decision dispatch(Payment p, SagaInstance s, EventPayload data, Instant now) {
        return switch (s.step()) {
            case AUTHORIZE -> afterAuthorize(p, s, data, now);
            case CAPTURE -> afterCapture(p, s, data, now);
            case VOID -> afterVoid(p, s, data, now);
            case INQUIRE ->
                    s.inquiryOperation() == AcquirerOperation.CAPTURE
                            ? afterCapture(p, s, data, now)
                            : afterAuthorize(p, s, data, now);
            // a finished saga waits for no command: currentCommandId is null, caught above
            case WAITING, DONE -> throw violation(s, data);
        };
    }

    /**
     * The merchant captures a MANUAL payment (P7-12), already moved to CAPTURE_PENDING by the
     * caller. Capture n+1 after a failed one gets a new {@code acquirer_request_id}.
     */
    public SagaCommand capture(Payment p, SagaInstance s, long amount, Instant now) {
        requireWaiting(s, "capture");
        return startCapture(p, s, amount, now);
    }

    /**
     * The payment was cancelled or expired while AUTHORIZED (P7-6, P7-11): release the hold. The
     * payment's final status is already committed with this; the void is retried until it lands.
     */
    public SagaCommand releaseHold(Payment p, SagaInstance s, Instant now) {
        requireWaiting(s, "void");
        return beginVoid(p, s, now);
    }

    /** The alarm of a saga whose {@link NextAction} is SEND went off. */
    public Decision onDue(Payment p, SagaInstance s, Instant now) {
        if (s.nextAction() != NextAction.SEND || s.status() != SagaStatus.RUNNING) {
            throw new IllegalStateException("Saga " + s.getId() + " has nothing to send");
        }
        SagaCommand command =
                switch (s.step()) {
                    case INQUIRE ->
                            new SagaCommand.Inquire(
                                    newCommandId(), s.inquiryOperation(), s.operationKey());
                    case VOID ->
                            new SagaCommand.Void(
                                    newCommandId(), s.operationKey(), authorizationKey(p));
                    // P11-4: the next try of a capture the acquirer never received
                    case CAPTURE ->
                            new SagaCommand.Capture(
                                    newCommandId(),
                                    s.operationKey(),
                                    authorizationKey(p),
                                    s.captureAmount());
                    default ->
                            throw new IllegalStateException(
                                    "Saga " + s.getId() + " can't send in step " + s.step());
                };
        s.resent(uuid(command.eventId()), deadline(now), now);
        return Decision.applied(List.of(), command);
    }

    // --- per step ------------------------------------------------------------------------------

    private Decision afterAuthorize(Payment p, SagaInstance s, EventPayload data, Instant now) {
        List<PaymentChange> changes = new ArrayList<>();
        SagaCommand command = null;
        switch (data) {
            case AuthorizationApprovedV1 a -> {
                changes.add(
                        new Authorized(
                                new Payment.Authorization(
                                        a.amountAuthorized(),
                                        currency(a.currency()),
                                        a.authorizationCode(),
                                        a.acquirerReference(),
                                        a.card().brand().name().toLowerCase(Locale.ROOT),
                                        a.card().last4())));
                if (p.getCaptureMethod() == CaptureMethod.AUTOMATIC) {
                    command = beginCapture(p, s, a.amountAuthorized(), changes, now);
                } else {
                    s.waitForMerchant(now); // the merchant captures (capture) or cancels
                }
            }
            case AuthorizationDeclinedV1 d -> {
                changes.add(new Declined(d.declineCode()));
                s.complete(now);
            }
            case OperationFailedV1 f -> {
                // Pending: the operation definitively failed. Unknown: the state machine only
                // allows DECLINED from OUTCOME_UNKNOWN (design §6.2).
                changes.add(
                        p.getStatus() == PaymentStatus.OUTCOME_UNKNOWN
                                ? new Declined(failureCode(f.failureCode()))
                                : new Failed(failureCode(f.failureCode())));
                s.complete(now);
            }
            case OperationOutcomeUnknownV1 u -> {
                if (s.step() == SagaStep.AUTHORIZE) {
                    changes.add(new OutcomeUnknown());
                    s.startInquiry(AcquirerOperation.AUTHORIZE, firstInquiry(now), now);
                } else {
                    stillUnknown(s, u, now);
                }
            }
            default -> throw violation(s, data);
        }
        return Decision.applied(changes, command);
    }

    private Decision afterCapture(Payment p, SagaInstance s, EventPayload data, Instant now) {
        List<PaymentChange> changes = new ArrayList<>();
        SagaCommand command = null;
        switch (data) {
            case CaptureSucceededV1 c -> {
                changes.add(new Captured(c.amountCaptured(), currency(c.currency())));
                s.complete(now);
            }
            case CaptureFailedV1 f -> command = captureFailed(p, s, f.failureCode(), changes, now);
            case OperationFailedV1 f -> {
                if (!(neverReceived(f) && retryCapture(p, s, now))) {
                    command = captureFailed(p, s, failureCode(f.failureCode()), changes, now);
                }
            }
            case OperationOutcomeUnknownV1 u -> {
                if (s.step() == SagaStep.CAPTURE) {
                    changes.add(new CaptureUnknown(s.captureAmount()));
                    s.startInquiry(AcquirerOperation.CAPTURE, firstInquiry(now), now);
                } else {
                    stillUnknown(s, u, now);
                }
            }
            default -> throw violation(s, data);
        }
        return Decision.applied(changes, command);
    }

    /**
     * P7-6: a void is retried until it succeeds; only a refusal needs a person.
     *
     * <ul>
     *   <li>Unknown: the void may have landed, so the <b>same</b> request id goes again, and
     *       authorization-service inquires instead of POSTing (7b: one POST per request id).
     *   <li>Failed (never sent, never processed): it did not happen, and the same request id would
     *       only get the same FAILED re-reply forever. The next try is {@code void:n+1}, a fresh
     *       POST: voiding is idempotent per authorization at the acquirer (§15.2).
     * </ul>
     */
    private Decision afterVoid(Payment p, SagaInstance s, EventPayload data, Instant now) {
        switch (data) {
            case VoidSucceededV1 v -> s.complete(now);
            case OperationFailedV1 f
                    when f.failureCode() == OperationFailureCode.ACQUIRER_REJECTED_REQUEST ->
                    // e.g. already captured: retrying can't help (7b §13.2 item 5)
                    s.stuck(VOID_REJECTED, now);
            case OperationFailedV1 f -> {
                int next = attemptOf(s.operationKey()) + 1;
                s.retryAs(
                        AcquirerRequestIds.of(p.publicId(), AcquirerOperation.VOID, next),
                        now.plus(voidDelay(s)),
                        now);
            }
            case OperationOutcomeUnknownV1 u -> s.sendAt(now.plus(voidDelay(s)), now);
            default -> throw violation(s, data);
        }
        return Decision.applied(List.of(), null);
    }

    /**
     * P11-4: the acquirer never received the request (the connection was refused, or the breaker
     * was open): nothing happened there, so a new try can't move money twice. A refusal ({@code
     * acquirer_rejected_request}) or "not processed" from an inquiry is not this case.
     */
    public static boolean neverReceived(OperationFailedV1 f) {
        return f.failureCode() == OperationFailureCode.ACQUIRER_UNREACHABLE;
    }

    /**
     * P11-4: schedule {@code capture:n+1} after a capture the acquirer never received, while the
     * authorization still holds. The payment stays CAPTURE_PENDING: from the merchant's side,
     * nothing went wrong yet. No command is in flight until the alarm, so a late duplicate of the
     * failed reply is stale.
     *
     * @return false when the next try would come after the authorization expired: then the capture
     *     failed, as before Phase 11
     */
    private boolean retryCapture(Payment p, SagaInstance s, Instant now) {
        if (s.step() != SagaStep.CAPTURE || p.getAuthorizedAt() == null) {
            return false;
        }
        Instant at = now.plus(neverSentDelay(s.stepAttempt(), properties));
        if (!at.isBefore(p.getAuthorizedAt().plus(properties.authorizationValidity()))) {
            return false;
        }
        s.captureRequested(s.captureAmount());
        s.retryAs(
                AcquirerRequestIds.of(p.publicId(), AcquirerOperation.CAPTURE, s.captureAttempt()),
                at,
                now);
        return true;
    }

    /** The wait before try n+1 of a never-received operation, after try {@code tries}. */
    public static Duration neverSentDelay(int tries, SagaProperties properties) {
        List<Duration> backoff = properties.neverSentBackoff();
        return backoff.get(Math.min(Math.max(tries - 1, 0), backoff.size() - 1));
    }

    /** n in {@code <payment>:<operation>:<n>} (P7-2). */
    static int attemptOf(String acquirerRequestId) {
        return Integer.parseInt(
                acquirerRequestId.substring(acquirerRequestId.lastIndexOf(':') + 1));
    }

    // --- shared moves --------------------------------------------------------------------------

    private SagaCommand beginCapture(
            Payment p, SagaInstance s, long amount, List<PaymentChange> changes, Instant now) {
        changes.add(new CapturePending(amount));
        return startCapture(p, s, amount, now);
    }

    private SagaCommand startCapture(Payment p, SagaInstance s, long amount, Instant now) {
        s.captureRequested(amount);
        String key =
                AcquirerRequestIds.of(p.publicId(), AcquirerOperation.CAPTURE, s.captureAttempt());
        SagaCommand command =
                new SagaCommand.Capture(newCommandId(), key, authorizationKey(p), amount);
        s.begin(SagaStep.CAPTURE, key, uuid(command.eventId()), deadline(now), now);
        return command;
    }

    /**
     * The capture definitively did not happen (P7-7). MANUAL: back to AUTHORIZED, the merchant
     * decides. AUTOMATIC: nobody will capture it, so cancel and release the hold.
     */
    private SagaCommand captureFailed(
            Payment p, SagaInstance s, String code, List<PaymentChange> changes, Instant now) {
        changes.add(new CaptureFailed(s.captureAmount(), code));
        if (p.getCaptureMethod() == CaptureMethod.MANUAL) {
            s.waitForMerchant(now);
            return null;
        }
        changes.add(new CancelledAfterCaptureFailure());
        return beginVoid(p, s, now);
    }

    /**
     * A void starts as {@code <payment>:void:1}; tries whose outcome is unknown reuse it, a try
     * that definitively failed moves to {@code void:n+1} (see {@code afterVoid}).
     */
    private SagaCommand beginVoid(Payment p, SagaInstance s, Instant now) {
        String key = AcquirerRequestIds.of(p.publicId(), AcquirerOperation.VOID, 1);
        SagaCommand command = new SagaCommand.Void(newCommandId(), key, authorizationKey(p));
        s.begin(SagaStep.VOID, key, uuid(command.eventId()), deadline(now), now);
        return command;
    }

    /**
     * §2.6/§2.8: a success the acquirer reports for a payment Paystream already ended, whatever
     * command it answers. Checked before the correlation check, because such a reply is, by
     * definition, an answer to no current command.
     *
     * <ul>
     *   <li>An approval of this payment's authorization while the payment is DECLINED or FAILED: we
     *       told the merchant "no", the payer has a hold. Void it (unless a void is already the
     *       saga's step). CANCELLED and EXPIRED payments already release their hold.
     *   <li>A capture success while the payment isn't capturing or captured: money moved and a void
     *       can't undo it. Counted and logged for a person (refunds are Phase 9).
     * </ul>
     *
     * @return null when the reply is not such a discrepancy
     */
    private Decision lateSuccess(Payment p, SagaInstance s, EventPayload data, Instant now) {
        PaymentStatus st = p.getStatus();
        if (data instanceof AuthorizationApprovedV1 a
                && (st == PaymentStatus.DECLINED || st == PaymentStatus.FAILED)
                && a.acquirerRequestId().equals(authorizationKey(p))
                && s.step() != SagaStep.VOID) {
            return Decision.discrepancy(
                    Decision.Discrepancy.LATE_AUTHORIZATION, beginVoid(p, s, now));
        }
        // only a payment that was authorized can have had a capture sent: a capture success
        // for one that never was (still AUTHORIZATION_PENDING, DECLINED...) is out of order or
        // foreign, and the correlation check below ignores it (F7-g)
        if (data instanceof CaptureSucceededV1 c
                && p.amountAuthorized().minorUnits() > 0
                && c.acquirerRequestId().startsWith(p.publicId() + ":capture:")
                && st != PaymentStatus.CAPTURE_PENDING
                && st != PaymentStatus.CAPTURE_UNKNOWN
                && st != PaymentStatus.CAPTURED) {
            return Decision.discrepancy(Decision.Discrepancy.LATE_CAPTURE, null);
        }
        return null;
    }

    private static void requireWaiting(SagaInstance s, String what) {
        if (s.status() != SagaStatus.WAITING || s.step() != SagaStep.WAITING) {
            // an AUTHORIZED payment's saga always waits for the merchant: a bug if not
            throw new IllegalStateException(
                    "Saga " + s.getId() + " is " + s.status() + "/" + s.step() + ", can't " + what);
        }
    }

    /**
     * An inquiry answered "still unknown": ask again later, or give up when the budget is spent. An
     * inquiry that was never sent (P14-11) is asked again soon and spends no step, up to the limit.
     */
    private void stillUnknown(SagaInstance s, OperationOutcomeUnknownV1 u, Instant now) {
        if (neverSent(u) && s.inquiryNotSent() < properties.inquiryNotSent().limit()) {
            s.inquiryNotSent(now.plus(notSentDelay(properties)), now);
            return;
        }
        int spent = s.stepAttempt() - s.inquiryNotSent();
        List<Duration> backoff = properties.inquiryBackoff();
        if (spent < backoff.size()) {
            s.sendAt(now.plus(backoff.get(spent)), now);
        } else {
            s.stuck(INQUIRY_BUDGET_SPENT, now);
        }
    }

    /**
     * P14-11: whether an inquiry's "unknown" means it never reached the bank. For an inquiry,
     * {@code acquirer_unreachable} is exactly that: no connection, an open breaker or a full
     * bulkhead in authorization-service. A 5xx, a timeout or a reset did reach the bank and spend a
     * step.
     */
    public static boolean neverSent(OperationOutcomeUnknownV1 u) {
        return u.reason() == UnknownOutcomeReason.ACQUIRER_UNREACHABLE;
    }

    /** P14-11: the wait before asking again, ±50 % so inquiries refused together don't stay so. */
    public static Duration notSentDelay(SagaProperties properties) {
        long ms = properties.inquiryNotSent().delay().toMillis();
        return Duration.ofMillis(ThreadLocalRandom.current().nextLong(ms / 2, ms + ms / 2 + 1));
    }

    private Duration voidDelay(SagaInstance s) {
        List<Duration> backoff = properties.voidBackoff();
        return backoff.get(Math.min(Math.max(s.stepAttempt() - 1, 0), backoff.size() - 1));
    }

    private static void checkSameOperation(SagaInstance s, EventPayload data) {
        String requestId = requestIdOf(data);
        if (!requestId.equals(s.operationKey())) {
            throw new SagaViolationException(
                    "Reply about "
                            + requestId
                            + " answers the command for "
                            + s.operationKey()
                            + " of saga "
                            + s.getId());
        }
    }

    private static String requestIdOf(EventPayload data) {
        return switch (data) {
            case AuthorizationApprovedV1 a -> a.acquirerRequestId();
            case AuthorizationDeclinedV1 d -> d.acquirerRequestId();
            case CaptureSucceededV1 c -> c.acquirerRequestId();
            case CaptureFailedV1 f -> f.acquirerRequestId();
            case VoidSucceededV1 v -> v.acquirerRequestId();
            case OperationFailedV1 f -> f.acquirerRequestId();
            case OperationOutcomeUnknownV1 u -> u.acquirerRequestId();
            default ->
                    throw new SagaViolationException(
                            data.getClass().getSimpleName() + " is not a saga reply");
        };
    }

    private static SagaViolationException violation(SagaInstance s, EventPayload data) {
        return new SagaViolationException(
                data.getClass().getSimpleName()
                        + " doesn't fit step "
                        + s.step()
                        + " of saga "
                        + s.getId());
    }

    /** Payment failure codes are Paystream's own words, prefixed for acquirer failures. */
    public static String failureCode(OperationFailureCode code) {
        return switch (code) {
            case NOT_PROCESSED -> NOT_PROCESSED;
            default -> code.name().toLowerCase(Locale.ROOT);
        };
    }

    private static Currency currency(String code) {
        return Currency.fromCode(code)
                .orElseThrow(() -> new SagaViolationException("Unknown currency " + code));
    }

    static String authorizationKey(Payment p) {
        return AcquirerRequestIds.of(p.publicId(), AcquirerOperation.AUTHORIZE, 1);
    }

    public java.time.Duration authorizationValidity() {
        return properties.authorizationValidity();
    }

    private Instant deadline(Instant now) {
        return now.plus(properties.overdueAfter());
    }

    private Instant firstInquiry(Instant now) {
        return now.plus(properties.inquiryBackoff().getFirst());
    }

    private static String newCommandId() {
        return PublicIds.newId(IdPrefix.EVENT);
    }

    static UUID uuid(String eventId) {
        return PublicIds.decode(IdPrefix.EVENT, eventId);
    }
}
