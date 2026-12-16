package com.paystream.payment.support;

import com.paystream.common.id.IdPrefix;
import com.paystream.events.EventEnvelope;
import com.paystream.events.EventPayload;
import com.paystream.events.authorization.AcquirerOperation;
import com.paystream.events.authorization.AcquirerRequestIds;
import com.paystream.events.authorization.AuthorizationApprovedV1;
import com.paystream.events.authorization.CaptureSucceededV1;
import com.paystream.events.authorization.Card;
import com.paystream.events.authorization.OperationOutcomeUnknownV1;
import com.paystream.events.authorization.UnknownOutcomeReason;
import com.paystream.events.authorization.Via;
import com.paystream.events.payment.CardBrand;
import com.paystream.test.outbox.OutboxTable;
import java.time.Instant;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;

/** Plays authorization-service: answers the saga's commands, read from the outbox. */
public final class SagaFixtures {

    private SagaFixtures() {}

    /** The saga's commands for one payment, oldest first. */
    public static List<EventEnvelope> commands(JdbcTemplate jdbc, String paymentId) {
        return OutboxTable.events(jdbc, IdPrefix.PAYMENT, paymentId).stream()
                .filter(e -> e.eventType().startsWith("authorization."))
                .toList();
    }

    public static EventEnvelope lastCommand(JdbcTemplate jdbc, String paymentId) {
        return commands(jdbc, paymentId).getLast();
    }

    /** A reply to {@code command}, as authorization-service builds it (7b Replies). */
    public static EventEnvelope reply(EventEnvelope command, EventPayload data) {
        return EventEnvelope.builder(data)
                .aggregateVersion(command.aggregateVersion())
                .merchantId(command.merchantId())
                .livemode(command.livemode())
                .occurredAt(Instant.now())
                .producer("authorization-service")
                .correlationId(command.correlationId())
                .causationId(command.eventId())
                .build();
    }

    public static String key(String paymentId, AcquirerOperation operation) {
        return AcquirerRequestIds.of(paymentId, operation, 1);
    }

    public static AuthorizationApprovedV1 approved(String paymentId, long amount, Via via) {
        return new AuthorizationApprovedV1(
                paymentId,
                key(paymentId, AcquirerOperation.AUTHORIZE),
                amount,
                "INR",
                "A1B2C3",
                "acq_auth_1",
                new Card(CardBrand.VISA, "4242"),
                via);
    }

    public static CaptureSucceededV1 captured(String paymentId, long amount) {
        return new CaptureSucceededV1(
                paymentId,
                key(paymentId, AcquirerOperation.CAPTURE),
                amount,
                "INR",
                "acq_capt_1",
                Via.REQUEST);
    }

    public static OperationOutcomeUnknownV1 unknown(String paymentId, AcquirerOperation op) {
        return new OperationOutcomeUnknownV1(
                paymentId, op, key(paymentId, op), UnknownOutcomeReason.TIMEOUT);
    }
}
