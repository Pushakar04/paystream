package com.paystream.payment.application.events;

import com.paystream.common.id.IdPrefix;
import com.paystream.common.id.PublicIds;
import com.paystream.events.EventEnvelope;
import com.paystream.events.EventPayload;
import com.paystream.events.authorization.AuthorizePaymentV1;
import com.paystream.events.authorization.CapturePaymentV1;
import com.paystream.events.authorization.InquireStatusV1;
import com.paystream.events.authorization.PaymentMethod;
import com.paystream.events.authorization.VoidAuthorizationV1;
import com.paystream.events.payment.PaymentMethodType;
import com.paystream.payment.domain.Payment;
import com.paystream.payment.saga.SagaCommand;
import java.time.Instant;
import java.util.Locale;

/**
 * Saga decisions → command envelopes for authorization-service (design §5.3). The envelope's {@code
 * event_id} is the one the saga already stored as the command a reply must answer (P7-2).
 */
public final class Commands {

    private Commands() {}

    /**
     * @param correlationId of the request or reply that led here; null for the scheduler
     * @param causationId the reply that led here; null for the API and the scheduler
     */
    public static EventEnvelope envelope(
            SagaCommand command, Payment p, Instant now, String correlationId, String causationId) {
        String paymentId = p.publicId();
        EventPayload data =
                switch (command) {
                    case SagaCommand.Authorize a ->
                            new AuthorizePaymentV1(
                                    paymentId,
                                    a.acquirerRequestId(),
                                    p.amount().minorUnits(),
                                    p.getCurrency().name(),
                                    new PaymentMethod(
                                            PaymentMethodType.valueOf(
                                                    p.getPaymentMethodType()
                                                            .toUpperCase(Locale.ROOT)),
                                            p.getPaymentMethodToken()));
                    case SagaCommand.Capture c ->
                            new CapturePaymentV1(
                                    paymentId,
                                    c.acquirerRequestId(),
                                    c.authorizationRequestId(),
                                    c.amount(),
                                    p.getCurrency().name());
                    case SagaCommand.Void v ->
                            new VoidAuthorizationV1(
                                    paymentId, v.acquirerRequestId(), v.authorizationRequestId());
                    case SagaCommand.Inquire i ->
                            new InquireStatusV1(paymentId, i.operation(), i.acquirerRequestId());
                };
        return envelope(command.eventId(), data, p, now, correlationId, causationId);
    }

    /**
     * Any command for authorization-service about {@code p}, with the event id the sender stored as
     * the one a reply must answer (refunds: {@code RefundProcess.Command}).
     */
    public static EventEnvelope envelope(
            String eventId,
            EventPayload data,
            Payment p,
            Instant now,
            String correlationId,
            String causationId) {
        return EventEnvelope.builder(data)
                .eventId(eventId)
                .aggregateVersion(p.getVersion())
                .merchantId(PublicIds.encode(IdPrefix.MERCHANT, p.getMerchantId()))
                .livemode(p.isLivemode())
                .occurredAt(now)
                .producer(PaymentEvents.PRODUCER)
                .correlationId(correlationId)
                .causationId(causationId)
                .build();
    }
}
