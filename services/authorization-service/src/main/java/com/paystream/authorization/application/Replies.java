package com.paystream.authorization.application;

import com.paystream.events.EventEnvelope;
import com.paystream.events.EventPayload;
import com.paystream.events.authorization.AcquirerOperation;
import com.paystream.events.authorization.AuthorizationApprovedV1;
import com.paystream.events.authorization.AuthorizationDeclinedV1;
import com.paystream.events.authorization.CaptureFailedV1;
import com.paystream.events.authorization.CaptureSucceededV1;
import com.paystream.events.authorization.Card;
import com.paystream.events.authorization.OperationFailedV1;
import com.paystream.events.authorization.OperationFailureCode;
import com.paystream.events.authorization.OperationOutcomeUnknownV1;
import com.paystream.events.authorization.RefundFailedReplyV1;
import com.paystream.events.authorization.RefundSucceededReplyV1;
import com.paystream.events.authorization.UnknownOutcomeReason;
import com.paystream.events.authorization.VoidSucceededV1;
import com.paystream.events.payment.CardBrand;
import java.time.Clock;
import java.util.Locale;

/**
 * Builds the reply to a command from the attempt row alone, so a first answer, a re-reply to a
 * redelivered command and an inquiry's answer all come out the same way.
 *
 * <p>The envelope copies {@code merchant_id}, {@code livemode}, {@code aggregate_version} and
 * {@code correlation_id} from the command, and sets {@code causation_id} to the command's {@code
 * event_id}: that is how the saga matches a reply to the command it is waiting for (P7-2).
 */
public class Replies {

    static final String PRODUCER = "authorization-service";

    private final Clock clock;

    public Replies(Clock clock) {
        this.clock = clock;
    }

    public EventEnvelope to(EventEnvelope command, Attempt a) {
        String payment = command.aggregateId();
        String id = a.acquirerRequestId();
        EventPayload data =
                switch (a.status()) {
                    case SUCCEEDED ->
                            switch (a.operation()) {
                                case AUTHORIZE ->
                                        new AuthorizationApprovedV1(
                                                payment,
                                                id,
                                                a.resultAmount(),
                                                a.currency(),
                                                a.authorizationCode(),
                                                a.acquirerReference(),
                                                new Card(brand(a.cardBrand()), a.cardLast4()),
                                                a.resolvedVia());
                                case CAPTURE ->
                                        new CaptureSucceededV1(
                                                payment,
                                                id,
                                                a.resultAmount(),
                                                a.currency(),
                                                a.acquirerReference(),
                                                a.resolvedVia());
                                case VOID -> new VoidSucceededV1(payment, id, a.resolvedVia());
                                case REFUND ->
                                        new RefundSucceededReplyV1(
                                                payment,
                                                id,
                                                a.resultAmount(),
                                                a.currency(),
                                                a.acquirerReference(),
                                                a.resolvedVia());
                                case UNKNOWN -> throw unexpected(a);
                            };
                    case DECLINED ->
                            switch (a.operation()) {
                                case AUTHORIZE ->
                                        new AuthorizationDeclinedV1(
                                                payment, id, a.outcomeCode(), a.resolvedVia());
                                case CAPTURE ->
                                        new CaptureFailedV1(
                                                payment, id, a.outcomeCode(), a.resolvedVia());
                                // There is no "void declined" reply: the acquirer refused to void
                                // (already captured, unknown authorization). The decline code stays
                                // on the row for the runbook; the saga (7d) must alert, not retry.
                                case VOID ->
                                        new OperationFailedV1(
                                                payment,
                                                AcquirerOperation.VOID,
                                                id,
                                                OperationFailureCode.ACQUIRER_REJECTED_REQUEST);
                                case REFUND ->
                                        new RefundFailedReplyV1(
                                                payment, id, a.outcomeCode(), a.resolvedVia());
                                case UNKNOWN -> throw unexpected(a);
                            };
                    case FAILED ->
                            new OperationFailedV1(
                                    payment,
                                    a.operation(),
                                    id,
                                    OperationFailureCode.valueOf(upper(a.outcomeCode())));
                    case UNKNOWN ->
                            new OperationOutcomeUnknownV1(
                                    payment,
                                    a.operation(),
                                    id,
                                    UnknownOutcomeReason.valueOf(upper(a.outcomeCode())));
                    case PENDING -> throw unexpected(a);
                };
        return envelope(command, data);
    }

    /**
     * An inquiry about a request id that has no attempt row. TX1 always comes before the POST, so
     * no row means we never sent it: definitely not processed.
     */
    public EventEnvelope neverSent(
            EventEnvelope command, AcquirerOperation operation, String acquirerRequestId) {
        return envelope(
                command,
                new OperationFailedV1(
                        command.aggregateId(),
                        operation,
                        acquirerRequestId,
                        OperationFailureCode.NOT_PROCESSED));
    }

    private EventEnvelope envelope(EventEnvelope command, EventPayload data) {
        return EventEnvelope.builder(data)
                .aggregateVersion(command.aggregateVersion())
                .merchantId(command.merchantId())
                .livemode(command.livemode())
                .occurredAt(clock.instant())
                .producer(PRODUCER)
                .correlationId(command.correlationId())
                .causationId(command.eventId())
                .build();
    }

    private static CardBrand brand(String value) {
        return CardBrand.valueOf(upper(value));
    }

    private static String upper(String value) {
        return value.toUpperCase(Locale.ROOT);
    }

    private static IllegalStateException unexpected(Attempt a) {
        return new IllegalStateException("no reply for " + a.operation() + " " + a.status());
    }
}
