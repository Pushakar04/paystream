package com.paystream.recon.projection;

import com.paystream.common.id.IdPrefix;
import com.paystream.common.id.PublicIds;
import com.paystream.events.EventEnvelope;
import com.paystream.events.EventType;
import com.paystream.events.authorization.AuthorizationApprovedV1;
import com.paystream.events.authorization.AuthorizationDeclinedV1;
import com.paystream.events.authorization.CaptureFailedV1;
import com.paystream.events.authorization.CaptureSucceededV1;
import com.paystream.events.authorization.OperationFailedV1;
import com.paystream.events.authorization.OperationOutcomeUnknownV1;
import com.paystream.events.authorization.RefundFailedReplyV1;
import com.paystream.events.authorization.RefundSucceededReplyV1;
import com.paystream.events.authorization.VoidSucceededV1;
import com.paystream.events.ledger.LedgerEntryPostedV1;
import com.paystream.events.payment.PaymentCapturedV1;
import com.paystream.events.refund.RefundSucceededV1;
import com.paystream.recon.projection.Fact.MovementKind;
import com.paystream.recon.projection.Fact.OurStatus;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/** Event → facts. Pure: no I/O, so every mapping is a unit test. */
public final class Projections {

    /** The events reconciliation reads; an unknown version of one of these is dead-lettered. */
    public static final Set<EventType> CONSUMED =
            Set.of(
                    EventType.AUTHORIZATION_APPROVED_V1,
                    EventType.AUTHORIZATION_DECLINED_V1,
                    EventType.CAPTURE_SUCCEEDED_V1,
                    EventType.CAPTURE_FAILED_V1,
                    EventType.VOID_SUCCEEDED_V1,
                    EventType.REFUND_SUCCEEDED_REPLY_V1,
                    EventType.REFUND_FAILED_REPLY_V1,
                    EventType.OPERATION_FAILED_V1,
                    EventType.OPERATION_OUTCOME_UNKNOWN_V1,
                    EventType.PAYMENT_CAPTURED_V1,
                    EventType.REFUND_SUCCEEDED_V1,
                    EventType.LEDGER_ENTRY_POSTED_V1);

    private Projections() {}

    /** The facts of a {@link #CONSUMED} event; empty for any other. */
    public static List<Fact> facts(EventEnvelope e) {
        Fact main =
                switch (e.data()) {
                    case AuthorizationApprovedV1 d ->
                            op(e, d.acquirerRequestId(), OurStatus.SUCCEEDED, d.amountAuthorized());
                    case AuthorizationDeclinedV1 d ->
                            op(e, d.acquirerRequestId(), OurStatus.DECLINED, null);
                    case CaptureSucceededV1 d ->
                            op(e, d.acquirerRequestId(), OurStatus.SUCCEEDED, d.amountCaptured());
                    case CaptureFailedV1 d ->
                            op(e, d.acquirerRequestId(), OurStatus.DECLINED, null);
                    case VoidSucceededV1 d ->
                            op(e, d.acquirerRequestId(), OurStatus.SUCCEEDED, null);
                    case RefundSucceededReplyV1 d ->
                            op(e, d.acquirerRequestId(), OurStatus.SUCCEEDED, d.amountRefunded());
                    case RefundFailedReplyV1 d ->
                            op(e, d.acquirerRequestId(), OurStatus.DECLINED, null);
                    case OperationFailedV1 d ->
                            op(e, d.acquirerRequestId(), OurStatus.FAILED, null);
                    case OperationOutcomeUnknownV1 d ->
                            op(e, d.acquirerRequestId(), OurStatus.UNKNOWN, null);
                    case PaymentCapturedV1 d ->
                            new Fact.Movement(
                                    MovementKind.CAPTURE,
                                    payment(d.paymentId()),
                                    payment(d.paymentId()),
                                    null,
                                    d.amountCaptured(),
                                    d.capturedAt());
                    case RefundSucceededV1 d ->
                            new Fact.Movement(
                                    MovementKind.REFUND,
                                    refund(d.refundId()),
                                    payment(d.paymentId()),
                                    d.acquirerRequestId(),
                                    d.amount(),
                                    d.succeededAt());
                    case LedgerEntryPostedV1 d ->
                            new Fact.Posting(
                                    d.entryType().name(),
                                    d.refundId() != null
                                            ? refund(d.refundId())
                                            : payment(d.paymentId()),
                                    payment(d.paymentId()),
                                    PublicIds.decode(IdPrefix.JOURNAL_ENTRY, d.journalEntryId()),
                                    d.amount());
                    default -> null;
                };
        if (main == null) {
            return List.of();
        }
        Fact.Payment owner =
                new Fact.Payment(
                        payment(e.aggregateId()),
                        PublicIds.decode(IdPrefix.MERCHANT, e.merchantId()),
                        Boolean.TRUE.equals(e.livemode()));
        return List.of(owner, main);
    }

    private static Fact.Operation op(
            EventEnvelope e, String requestId, OurStatus status, Long amount) {
        return new Fact.Operation(
                requestId,
                payment(e.aggregateId()),
                requestId.split(":")[1], // the word of <payment>:<operation>:<n>, checked upstream
                status,
                amount,
                LocalDate.ofInstant(e.occurredAt(), ZoneOffset.UTC),
                e.occurredAt(),
                PublicIds.decode(IdPrefix.EVENT, e.eventId()));
    }

    private static UUID payment(String id) {
        return PublicIds.decode(IdPrefix.PAYMENT, id);
    }

    private static UUID refund(String id) {
        return PublicIds.decode(IdPrefix.REFUND, id);
    }
}
