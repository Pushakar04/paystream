package com.paystream.payment.resolution;

import com.paystream.events.EventPayload;
import com.paystream.events.authorization.AcquirerOperation;
import com.paystream.events.authorization.AuthorizationApprovedV1;
import com.paystream.events.authorization.AuthorizationDeclinedV1;
import com.paystream.events.authorization.CaptureFailedV1;
import com.paystream.events.authorization.CaptureSucceededV1;
import com.paystream.events.authorization.OperationFailedV1;
import com.paystream.events.authorization.OperationFailureCode;
import com.paystream.events.authorization.Via;
import com.paystream.events.authorization.VoidSucceededV1;
import com.paystream.events.reconciliation.OutcomeResolvedV1;
import com.paystream.events.reconciliation.ResolvedOutcome;
import com.paystream.payment.saga.SagaViolationException;

/**
 * A payment operation's resolution as the reply it stands for (Phase 9 design §2.11: "exactly like
 * an inquiry answer"). Pure. The saga then decides with the code that decides on replies, so a
 * resolution can't take a path a reply couldn't.
 *
 * <p>The built reply exists only in memory, never on the wire. Its {@code via} is {@code INQUIRY},
 * the closest wire word ("found after the fact"); payment-service records no {@code via} for
 * payments, and refunds, which do, record {@code RECONCILIATION} (see {@code RefundProcess}).
 */
public final class Resolutions {

    static final String DECLINED = "declined";
    static final String CAPTURE_DECLINED = "capture_declined";

    private Resolutions() {}

    /** Refunds are resolved by {@code RefundProcess}; every other operation by the saga. */
    public static boolean isRefund(OutcomeResolvedV1 r) {
        return r.operation() == AcquirerOperation.REFUND;
    }

    /**
     * @throws SagaViolationException for an operation or outcome this build doesn't know: never
     *     guessed, dead-lettered until a build that knows it replays it
     */
    public static EventPayload answer(OutcomeResolvedV1 r) {
        String pay = r.paymentId();
        String req = r.acquirerRequestId();
        AcquirerOperation op = known(r);
        if (op == AcquirerOperation.REFUND) {
            throw new SagaViolationException("Not a payment operation: " + req);
        }
        if (r.outcome() == ResolvedOutcome.UNKNOWN) {
            throw new SagaViolationException("Resolution of " + req + " with an unknown outcome");
        }
        if (r.outcome() == ResolvedOutcome.NOT_PROCESSED) {
            return new OperationFailedV1(pay, op, req, OperationFailureCode.NOT_PROCESSED);
        }
        boolean ok = r.outcome() == ResolvedOutcome.SUCCEEDED;
        return switch (op) {
            case AUTHORIZE ->
                    ok
                            ? new AuthorizationApprovedV1(
                                    pay,
                                    req,
                                    r.amount(),
                                    r.currency(),
                                    r.authorizationCode(),
                                    r.acquirerReference(),
                                    r.card(),
                                    Via.INQUIRY)
                            : new AuthorizationDeclinedV1(
                                    pay, req, reason(r, DECLINED), Via.INQUIRY);
            case CAPTURE ->
                    ok
                            ? new CaptureSucceededV1(
                                    pay,
                                    req,
                                    r.amount(),
                                    r.currency(),
                                    r.acquirerReference(),
                                    Via.INQUIRY)
                            : new CaptureFailedV1(
                                    pay, req, reason(r, CAPTURE_DECLINED), Via.INQUIRY);
            case VOID ->
                    ok
                            ? new VoidSucceededV1(pay, req, Via.INQUIRY)
                            : new OperationFailedV1(
                                    pay,
                                    AcquirerOperation.VOID,
                                    req,
                                    OperationFailureCode.ACQUIRER_REJECTED_REQUEST);
            case REFUND, UNKNOWN ->
                    throw new SagaViolationException("Not a payment operation: " + req);
        };
    }

    private static AcquirerOperation known(OutcomeResolvedV1 r) {
        if (r.operation() == AcquirerOperation.UNKNOWN) {
            throw new SagaViolationException(
                    "Resolution of " + r.acquirerRequestId() + " for an unknown operation");
        }
        return r.operation();
    }

    private static String reason(OutcomeResolvedV1 r, String fallback) {
        return r.declineCode() != null ? r.declineCode() : fallback;
    }
}
