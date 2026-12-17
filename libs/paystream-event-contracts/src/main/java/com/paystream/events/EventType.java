package com.paystream.events;

import com.paystream.events.authorization.AuthorizationApprovedV1;
import com.paystream.events.authorization.AuthorizationDeclinedV1;
import com.paystream.events.authorization.AuthorizePaymentV1;
import com.paystream.events.authorization.CaptureFailedV1;
import com.paystream.events.authorization.CapturePaymentV1;
import com.paystream.events.authorization.CaptureSucceededV1;
import com.paystream.events.authorization.InquireStatusV1;
import com.paystream.events.authorization.OperationFailedV1;
import com.paystream.events.authorization.OperationOutcomeUnknownV1;
import com.paystream.events.authorization.RefundFailedReplyV1;
import com.paystream.events.authorization.RefundPaymentV1;
import com.paystream.events.authorization.RefundSucceededReplyV1;
import com.paystream.events.authorization.VoidAuthorizationV1;
import com.paystream.events.authorization.VoidSucceededV1;
import com.paystream.events.ledger.LedgerEntryPostedV1;
import com.paystream.events.merchant.ApiKeyCreatedV1;
import com.paystream.events.merchant.ApiKeyRevokedV1;
import com.paystream.events.merchant.MerchantRegisteredV1;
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
import com.paystream.events.payment.PaymentOutcomeUnknownV1;
import com.paystream.events.reconciliation.DiscrepancyDetectedV1;
import com.paystream.events.reconciliation.OutcomeResolvedV1;
import com.paystream.events.refund.RefundCreatedV1;
import com.paystream.events.refund.RefundFailedV1;
import com.paystream.events.refund.RefundSucceededV1;
import java.util.Optional;

/**
 * Every event type and version that exists, and where it goes.
 *
 * <p>Phase 5 defined only events whose producer behaviour already existed (decision P5-5). Phase 7
 * defines the authorization commands, replies and payment events first (PR 7a), so that both sides
 * of the topic build against one reviewed contract before either producer exists (P7-14). A new
 * event, or a new version of one, is a new constant here plus a schema, samples and a lock entry. A
 * new version never replaces the old constant while any producer still publishes it.
 */
public enum EventType {
    PAYMENT_CREATED_V1(
            "payment.created",
            1,
            AggregateType.PAYMENT,
            Topics.PAYMENT_EVENTS,
            PaymentCreatedV1.class),
    PAYMENT_CANCELLED_V1(
            "payment.cancelled",
            1,
            AggregateType.PAYMENT,
            Topics.PAYMENT_EVENTS,
            PaymentCancelledV1.class),
    PAYMENT_EXPIRED_V1(
            "payment.expired",
            1,
            AggregateType.PAYMENT,
            Topics.PAYMENT_EVENTS,
            PaymentExpiredV1.class),
    AUTHORIZE_PAYMENT_V1(
            "authorization.authorize_payment",
            1,
            AggregateType.PAYMENT,
            Topics.AUTHORIZATION_COMMANDS,
            AuthorizePaymentV1.class),
    CAPTURE_PAYMENT_V1(
            "authorization.capture_payment",
            1,
            AggregateType.PAYMENT,
            Topics.AUTHORIZATION_COMMANDS,
            CapturePaymentV1.class),
    VOID_AUTHORIZATION_V1(
            "authorization.void_authorization",
            1,
            AggregateType.PAYMENT,
            Topics.AUTHORIZATION_COMMANDS,
            VoidAuthorizationV1.class),
    INQUIRE_STATUS_V1(
            "authorization.inquire_status",
            1,
            AggregateType.PAYMENT,
            Topics.AUTHORIZATION_COMMANDS,
            InquireStatusV1.class),
    AUTHORIZATION_APPROVED_V1(
            "authorization.approved",
            1,
            AggregateType.PAYMENT,
            Topics.AUTHORIZATION_REPLIES,
            AuthorizationApprovedV1.class),
    AUTHORIZATION_DECLINED_V1(
            "authorization.declined",
            1,
            AggregateType.PAYMENT,
            Topics.AUTHORIZATION_REPLIES,
            AuthorizationDeclinedV1.class),
    CAPTURE_SUCCEEDED_V1(
            "authorization.capture_succeeded",
            1,
            AggregateType.PAYMENT,
            Topics.AUTHORIZATION_REPLIES,
            CaptureSucceededV1.class),
    CAPTURE_FAILED_V1(
            "authorization.capture_failed",
            1,
            AggregateType.PAYMENT,
            Topics.AUTHORIZATION_REPLIES,
            CaptureFailedV1.class),
    VOID_SUCCEEDED_V1(
            "authorization.void_succeeded",
            1,
            AggregateType.PAYMENT,
            Topics.AUTHORIZATION_REPLIES,
            VoidSucceededV1.class),
    OPERATION_FAILED_V1(
            "authorization.operation_failed",
            1,
            AggregateType.PAYMENT,
            Topics.AUTHORIZATION_REPLIES,
            OperationFailedV1.class),
    OPERATION_OUTCOME_UNKNOWN_V1(
            "authorization.operation_outcome_unknown",
            1,
            AggregateType.PAYMENT,
            Topics.AUTHORIZATION_REPLIES,
            OperationOutcomeUnknownV1.class),
    PAYMENT_AUTHORIZATION_PENDING_V1(
            "payment.authorization_pending",
            1,
            AggregateType.PAYMENT,
            Topics.PAYMENT_EVENTS,
            PaymentAuthorizationPendingV1.class),
    PAYMENT_AUTHORIZED_V1(
            "payment.authorized",
            1,
            AggregateType.PAYMENT,
            Topics.PAYMENT_EVENTS,
            PaymentAuthorizedV1.class),
    PAYMENT_DECLINED_V1(
            "payment.declined",
            1,
            AggregateType.PAYMENT,
            Topics.PAYMENT_EVENTS,
            PaymentDeclinedV1.class),
    PAYMENT_FAILED_V1(
            "payment.failed",
            1,
            AggregateType.PAYMENT,
            Topics.PAYMENT_EVENTS,
            PaymentFailedV1.class),
    PAYMENT_OUTCOME_UNKNOWN_V1(
            "payment.outcome_unknown",
            1,
            AggregateType.PAYMENT,
            Topics.PAYMENT_EVENTS,
            PaymentOutcomeUnknownV1.class),
    PAYMENT_CAPTURE_PENDING_V1(
            "payment.capture_pending",
            1,
            AggregateType.PAYMENT,
            Topics.PAYMENT_EVENTS,
            PaymentCapturePendingV1.class),
    PAYMENT_CAPTURED_V1(
            "payment.captured",
            1,
            AggregateType.PAYMENT,
            Topics.PAYMENT_EVENTS,
            PaymentCapturedV1.class),
    PAYMENT_CAPTURE_UNKNOWN_V1(
            "payment.capture_unknown",
            1,
            AggregateType.PAYMENT,
            Topics.PAYMENT_EVENTS,
            PaymentCaptureUnknownV1.class),
    PAYMENT_CAPTURE_FAILED_V1(
            "payment.capture_failed",
            1,
            AggregateType.PAYMENT,
            Topics.PAYMENT_EVENTS,
            PaymentCaptureFailedV1.class),
    REFUND_CREATED_V1(
            "refund.created",
            1,
            AggregateType.PAYMENT,
            Topics.PAYMENT_EVENTS,
            RefundCreatedV1.class),
    REFUND_SUCCEEDED_V1(
            "refund.succeeded",
            1,
            AggregateType.PAYMENT,
            Topics.PAYMENT_EVENTS,
            RefundSucceededV1.class),
    REFUND_FAILED_V1(
            "refund.failed", 1, AggregateType.PAYMENT, Topics.PAYMENT_EVENTS, RefundFailedV1.class),
    REFUND_PAYMENT_V1(
            "authorization.refund_payment",
            1,
            AggregateType.PAYMENT,
            Topics.AUTHORIZATION_COMMANDS,
            RefundPaymentV1.class),
    REFUND_SUCCEEDED_REPLY_V1(
            "authorization.refund_succeeded",
            1,
            AggregateType.PAYMENT,
            Topics.AUTHORIZATION_REPLIES,
            RefundSucceededReplyV1.class),
    REFUND_FAILED_REPLY_V1(
            "authorization.refund_failed",
            1,
            AggregateType.PAYMENT,
            Topics.AUTHORIZATION_REPLIES,
            RefundFailedReplyV1.class),
    MERCHANT_REGISTERED_V1(
            "merchant.registered",
            1,
            AggregateType.MERCHANT,
            Topics.MERCHANT_EVENTS,
            MerchantRegisteredV1.class),
    API_KEY_CREATED_V1(
            "api_key.created",
            1,
            AggregateType.API_KEY,
            Topics.MERCHANT_EVENTS,
            ApiKeyCreatedV1.class),
    API_KEY_REVOKED_V1(
            "api_key.revoked",
            1,
            AggregateType.API_KEY,
            Topics.MERCHANT_EVENTS,
            ApiKeyRevokedV1.class),
    LEDGER_ENTRY_POSTED_V1(
            "ledger.entry_posted",
            1,
            AggregateType.PAYMENT,
            Topics.LEDGER_EVENTS,
            LedgerEntryPostedV1.class),
    DISCREPANCY_DETECTED_V1(
            "reconciliation.discrepancy_detected",
            1,
            AggregateType.PAYMENT,
            Topics.RECONCILIATION_EVENTS,
            DiscrepancyDetectedV1.class),
    OUTCOME_RESOLVED_V1(
            "reconciliation.outcome_resolved",
            1,
            AggregateType.PAYMENT,
            Topics.RECONCILIATION_EVENTS,
            OutcomeResolvedV1.class);

    private final String type;
    private final int version;
    private final AggregateType aggregateType;
    private final TopicSpec topic;
    private final Class<? extends EventPayload> payloadClass;

    EventType(
            String type,
            int version,
            AggregateType aggregateType,
            TopicSpec topic,
            Class<? extends EventPayload> payloadClass) {
        this.type = type;
        this.version = version;
        this.aggregateType = aggregateType;
        this.topic = topic;
        this.payloadClass = payloadClass;
    }

    /** The wire name, e.g. {@code payment.created}. */
    public String type() {
        return type;
    }

    public int version() {
        return version;
    }

    public AggregateType aggregateType() {
        return aggregateType;
    }

    public TopicSpec topic() {
        return topic;
    }

    public Class<? extends EventPayload> payloadClass() {
        return payloadClass;
    }

    /** Empty means "a type or version this build doesn't know": skip it, don't fail (§2.6). */
    public static Optional<EventType> find(String type, int version) {
        for (EventType t : values()) {
            if (t.type.equals(type) && t.version == version) {
                return Optional.of(t);
            }
        }
        return Optional.empty();
    }

    @Override
    public String toString() {
        return type + ".v" + version;
    }
}
