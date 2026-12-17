package com.paystream.notification.event;

import com.paystream.events.EventEnvelope;
import com.paystream.events.payment.CaptureMethod;
import com.paystream.events.payment.PaymentAuthorizedV1;
import com.paystream.events.payment.PaymentCancelledV1;
import com.paystream.events.payment.PaymentCaptureFailedV1;
import com.paystream.events.payment.PaymentCapturedV1;
import com.paystream.events.payment.PaymentDeclinedV1;
import com.paystream.events.payment.PaymentExpiredV1;
import com.paystream.events.payment.PaymentFailedV1;
import com.paystream.events.payment.PaymentOutcomeUnknownV1;
import com.paystream.events.payment.PaymentStatus;
import com.paystream.events.refund.RefundFailedV1;
import com.paystream.events.refund.RefundSucceededV1;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Locale;
import java.util.Optional;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Internal payment event → the public webhook body (design §2.3, P10-2): a pure function.
 *
 * <p>The public shape is its own contract ({@code paystream-events/public/schemas}), so internal
 * fields (producer, correlation ids, acquirer request ids, the saga's steps) never reach merchants,
 * and an internal refactor doesn't break them. {@code data.object} holds what the event knows, with
 * the field names and values of {@code GET /v1/payments/{id}} and {@code GET /v1/refunds/{id}};
 * {@code object_version} is the payment's {@code aggregate_version}, so a merchant can drop an
 * update older than one it already applied (webhooks are unordered).
 *
 * <p>Only the 10 public types produce a body. Everything else ({@code payment.created}, the
 * transient {@code *_pending} states, {@code refund.created}) returns empty.
 */
public final class PublicEvents {

    /**
     * @param objectId {@code pay_…} or {@code re_…}: what the event is about
     * @param body the exact bytes that are signed and sent, on every attempt
     */
    public record PublicEvent(
            String eventId, String type, String objectId, Instant created, byte[] body) {}

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final DateTimeFormatter MILLIS =
            DateTimeFormatter.ofPattern("uuuu-MM-dd'T'HH:mm:ss.SSS'Z'").withZone(ZoneOffset.UTC);

    private PublicEvents() {}

    public static Optional<PublicEvent> from(EventEnvelope e) {
        ObjectNode object = JSON.createObjectNode();
        String type = e.eventType();
        switch (e.data()) {
            case PaymentAuthorizedV1 p -> {
                payment(object, p.paymentId(), p.status(), p.amount(), p.currency());
                object.put("amount_authorized", p.amountAuthorized());
                object.put("capture_method", captureMethod(p.captureMethod()));
                ObjectNode method = object.putObject("payment_method");
                method.put("brand", JSON.convertValue(p.cardBrand(), String.class));
                method.put("last4", p.cardLast4());
                object.put("authorized_at", ts(p.authorizedAt()));
            }
            case PaymentCapturedV1 p -> {
                payment(object, p.paymentId(), p.status(), p.amount(), p.currency());
                object.put("amount_captured", p.amountCaptured());
                object.put("captured_at", ts(p.capturedAt()));
            }
            case PaymentDeclinedV1 p -> {
                payment(object, p.paymentId(), p.status(), p.amount(), p.currency());
                object.put("failure_code", p.declineCode()); // GET shows the decline code here
            }
            case PaymentFailedV1 p -> {
                payment(object, p.paymentId(), p.status(), p.amount(), p.currency());
                object.put("failure_code", p.failureCode());
            }
            case PaymentCancelledV1 p -> {
                payment(object, p.paymentId(), p.status(), p.amount(), p.currency());
                object.put(
                        "cancellation_reason",
                        JSON.convertValue(p.cancellationReason(), String.class));
            }
            case PaymentExpiredV1 p ->
                    payment(object, p.paymentId(), p.status(), p.amount(), p.currency());
            case PaymentOutcomeUnknownV1 p ->
                    payment(object, p.paymentId(), p.status(), p.amount(), p.currency());
            case PaymentCaptureFailedV1 p -> {
                payment(object, p.paymentId(), p.status(), p.amount(), p.currency());
                object.put("failure_code", p.failureCode());
            }
            case RefundSucceededV1 r ->
                    refund(object, r.refundId(), r.paymentId(), r.amount(), r.currency(), type);
            case RefundFailedV1 r -> {
                refund(object, r.refundId(), r.paymentId(), r.amount(), r.currency(), type);
                object.put("failure_code", r.failureCode());
            }
            default -> {
                return Optional.empty(); // not a public type (§2.3)
            }
        }
        ObjectNode body = JSON.createObjectNode();
        body.put("id", e.eventId());
        body.put("object", "event");
        body.put("type", type);
        body.put("created", ts(e.occurredAt()));
        body.put("livemode", Boolean.TRUE.equals(e.livemode()));
        ObjectNode data = body.putObject("data");
        data.set("object", object);
        data.put("object_version", e.aggregateVersion());
        return Optional.of(
                new PublicEvent(
                        e.eventId(),
                        type,
                        object.path("id").asString(),
                        e.occurredAt(),
                        JSON.writeValueAsBytes(body)));
    }

    private static void payment(
            ObjectNode o, String id, PaymentStatus status, long amount, String currency) {
        o.put("id", id);
        o.put("object", "payment");
        o.put("status", status.name()); // the same value as GET /v1/payments/{id}
        o.put("amount", amount);
        o.put("currency", currency);
    }

    private static void refund(
            ObjectNode o, String id, String paymentId, long amount, String currency, String type) {
        o.put("id", id);
        o.put("object", "refund");
        o.put("payment_id", paymentId);
        o.put("amount", amount);
        o.put("currency", currency);
        // GET /v1/refunds shows pending | succeeded | failed (P9-5); the type says which
        o.put("status", type.substring(type.indexOf('.') + 1).toLowerCase(Locale.ROOT));
    }

    private static String captureMethod(CaptureMethod m) {
        return m.name();
    }

    private static String ts(Instant instant) {
        return MILLIS.format(instant);
    }
}
