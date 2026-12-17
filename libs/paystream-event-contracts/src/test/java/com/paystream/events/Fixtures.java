package com.paystream.events;

import com.paystream.common.id.IdPrefix;
import com.paystream.common.id.PublicIds;
import com.paystream.events.authorization.AcquirerOperation;
import com.paystream.events.authorization.AuthorizationApprovedV1;
import com.paystream.events.authorization.AuthorizationDeclinedV1;
import com.paystream.events.authorization.AuthorizePaymentV1;
import com.paystream.events.authorization.CaptureFailedV1;
import com.paystream.events.authorization.CapturePaymentV1;
import com.paystream.events.authorization.CaptureSucceededV1;
import com.paystream.events.authorization.Card;
import com.paystream.events.authorization.InquireStatusV1;
import com.paystream.events.authorization.OperationFailedV1;
import com.paystream.events.authorization.OperationFailureCode;
import com.paystream.events.authorization.OperationOutcomeUnknownV1;
import com.paystream.events.authorization.PaymentMethod;
import com.paystream.events.authorization.RefundFailedReplyV1;
import com.paystream.events.authorization.RefundPaymentV1;
import com.paystream.events.authorization.RefundSucceededReplyV1;
import com.paystream.events.authorization.UnknownOutcomeReason;
import com.paystream.events.authorization.Via;
import com.paystream.events.authorization.VoidAuthorizationV1;
import com.paystream.events.authorization.VoidSucceededV1;
import com.paystream.events.ledger.LedgerDirection;
import com.paystream.events.ledger.LedgerEntryPostedV1;
import com.paystream.events.ledger.LedgerEntryType;
import com.paystream.events.ledger.LedgerLine;
import com.paystream.events.merchant.ApiKeyCreatedV1;
import com.paystream.events.merchant.ApiKeyRevokedV1;
import com.paystream.events.merchant.MerchantRegisteredV1;
import com.paystream.events.merchant.MerchantStatus;
import com.paystream.events.payment.CancellationReason;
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
import com.paystream.events.reconciliation.DiscrepancyDetectedV1;
import com.paystream.events.reconciliation.DiscrepancyKind;
import com.paystream.events.reconciliation.OutcomeResolvedV1;
import com.paystream.events.reconciliation.ResolvedOutcome;
import com.paystream.events.refund.RefundCreatedV1;
import com.paystream.events.refund.RefundFailedV1;
import com.paystream.events.refund.RefundReason;
import com.paystream.events.refund.RefundSucceededV1;
import java.time.Instant;
import java.util.List;

/**
 * One valid event per type, built the way a producer would build it (records + builder), not from
 * the sample files. Encoding these and validating against the schemas proves the Java side writes
 * what the contract says.
 */
final class Fixtures {

    static final Instant NOW = Instant.parse("2026-12-14T10:15:30.123456Z"); // micros on purpose
    static final String MERCHANT = PublicIds.newId(IdPrefix.MERCHANT);
    static final String PAYMENT = PublicIds.newId(IdPrefix.PAYMENT);
    static final String API_KEY = PublicIds.newId(IdPrefix.API_KEY);

    static final String AUTHORIZE_1 = PAYMENT + ":authorize:1";
    static final String CAPTURE_1 = PAYMENT + ":capture:1";
    static final String VOID_1 = PAYMENT + ":void:1";
    static final String REFUND_1 = PAYMENT + ":refund:1";

    private Fixtures() {}

    static EventPayload payload(EventType type) {
        return switch (type) {
            case PAYMENT_CREATED_V1 ->
                    new PaymentCreatedV1(
                            PAYMENT,
                            PaymentStatus.CREATED,
                            125_000,
                            "INR",
                            CaptureMethod.AUTOMATIC,
                            PaymentMethodType.CARD,
                            NOW.plusSeconds(86_400),
                            NOW);
            case PAYMENT_CANCELLED_V1 ->
                    new PaymentCancelledV1(
                            PAYMENT,
                            PaymentStatus.CANCELLED,
                            125_000,
                            "INR",
                            CancellationReason.DUPLICATE,
                            NOW,
                            PaymentStatus.AUTHORIZED);
            case PAYMENT_EXPIRED_V1 ->
                    new PaymentExpiredV1(
                            PAYMENT,
                            PaymentStatus.EXPIRED,
                            4_500,
                            "JPY",
                            NOW,
                            PaymentStatus.CREATED);
            // --- Phase 7: commands -------------------------------------------------------------
            case AUTHORIZE_PAYMENT_V1 ->
                    new AuthorizePaymentV1(
                            PAYMENT,
                            AUTHORIZE_1,
                            125_000,
                            "INR",
                            new PaymentMethod(PaymentMethodType.CARD, "tok_visa"));
            case CAPTURE_PAYMENT_V1 ->
                    new CapturePaymentV1(PAYMENT, CAPTURE_1, AUTHORIZE_1, 100_000, "INR");
            case VOID_AUTHORIZATION_V1 -> new VoidAuthorizationV1(PAYMENT, VOID_1, AUTHORIZE_1);
            case INQUIRE_STATUS_V1 ->
                    new InquireStatusV1(PAYMENT, AcquirerOperation.CAPTURE, CAPTURE_1);
            // --- Phase 7: replies --------------------------------------------------------------
            case AUTHORIZATION_APPROVED_V1 ->
                    new AuthorizationApprovedV1(
                            PAYMENT,
                            AUTHORIZE_1,
                            125_000,
                            "INR",
                            "A1B2C3",
                            "acq_7f3a9c21",
                            new Card(CardBrand.VISA, "4242"),
                            Via.INQUIRY);
            case AUTHORIZATION_DECLINED_V1 ->
                    new AuthorizationDeclinedV1(PAYMENT, AUTHORIZE_1, "do_not_honor", Via.REQUEST);
            case CAPTURE_SUCCEEDED_V1 ->
                    new CaptureSucceededV1(
                            PAYMENT, CAPTURE_1, 100_000, "INR", "acq_7f3a9c22", Via.REQUEST);
            case CAPTURE_FAILED_V1 ->
                    new CaptureFailedV1(PAYMENT, CAPTURE_1, "authorization_expired", Via.REQUEST);
            case VOID_SUCCEEDED_V1 -> new VoidSucceededV1(PAYMENT, VOID_1, Via.INQUIRY);
            case OPERATION_FAILED_V1 ->
                    new OperationFailedV1(
                            PAYMENT,
                            AcquirerOperation.AUTHORIZE,
                            AUTHORIZE_1,
                            OperationFailureCode.NOT_PROCESSED);
            case OPERATION_OUTCOME_UNKNOWN_V1 ->
                    new OperationOutcomeUnknownV1(
                            PAYMENT,
                            AcquirerOperation.VOID,
                            VOID_1,
                            UnknownOutcomeReason.ACQUIRER_5XX);
            // --- Phase 7: payment events -------------------------------------------------------
            case PAYMENT_AUTHORIZATION_PENDING_V1 ->
                    new PaymentAuthorizationPendingV1(
                            PAYMENT,
                            PaymentStatus.AUTHORIZATION_PENDING,
                            125_000,
                            "INR",
                            CaptureMethod.MANUAL,
                            NOW);
            case PAYMENT_AUTHORIZED_V1 ->
                    new PaymentAuthorizedV1(
                            PAYMENT,
                            PaymentStatus.AUTHORIZED,
                            125_000,
                            "INR",
                            125_000,
                            CaptureMethod.MANUAL,
                            CardBrand.MASTERCARD,
                            "4444",
                            NOW);
            case PAYMENT_DECLINED_V1 ->
                    new PaymentDeclinedV1(
                            PAYMENT, PaymentStatus.DECLINED, 125_000, "INR", "do_not_honor", NOW);
            case PAYMENT_FAILED_V1 ->
                    new PaymentFailedV1(
                            PAYMENT,
                            PaymentStatus.FAILED,
                            125_000,
                            "INR",
                            "acquirer_unreachable",
                            NOW);
            case PAYMENT_OUTCOME_UNKNOWN_V1 ->
                    new PaymentOutcomeUnknownV1(
                            PAYMENT, PaymentStatus.OUTCOME_UNKNOWN, 125_000, "INR", NOW);
            case PAYMENT_CAPTURE_PENDING_V1 ->
                    new PaymentCapturePendingV1(
                            PAYMENT, PaymentStatus.CAPTURE_PENDING, 125_000, "INR", 100_000, NOW);
            case PAYMENT_CAPTURED_V1 ->
                    new PaymentCapturedV1(
                            PAYMENT, PaymentStatus.CAPTURED, 125_000, "INR", 100_000, NOW);
            case PAYMENT_CAPTURE_UNKNOWN_V1 ->
                    new PaymentCaptureUnknownV1(
                            PAYMENT, PaymentStatus.CAPTURE_UNKNOWN, 125_000, "INR", 100_000, NOW);
            case PAYMENT_CAPTURE_FAILED_V1 ->
                    new PaymentCaptureFailedV1(
                            PAYMENT,
                            PaymentStatus.AUTHORIZED,
                            125_000,
                            "INR",
                            100_000,
                            "authorization_expired",
                            NOW);
            case REFUND_CREATED_V1 ->
                    new RefundCreatedV1(
                            PublicIds.newId(IdPrefix.REFUND),
                            PAYMENT,
                            40_000,
                            "INR",
                            NOW,
                            RefundReason.REQUESTED_BY_CUSTOMER);
            case REFUND_SUCCEEDED_V1 ->
                    new RefundSucceededV1(
                            PublicIds.newId(IdPrefix.REFUND),
                            PAYMENT,
                            40_000,
                            "INR",
                            REFUND_1,
                            PaymentStatus.PARTIALLY_REFUNDED,
                            40_000,
                            NOW);
            case DISCREPANCY_DETECTED_V1 ->
                    new DiscrepancyDetectedV1(
                            DiscrepancyKind.MISSING_IN_LEDGER,
                            PAYMENT,
                            CAPTURE_1,
                            null,
                            "2026-12-20",
                            125_000L,
                            125_000L,
                            NOW);
            case OUTCOME_RESOLVED_V1 ->
                    new OutcomeResolvedV1(
                            PAYMENT,
                            AcquirerOperation.AUTHORIZE,
                            AUTHORIZE_1,
                            ResolvedOutcome.SUCCEEDED,
                            "2026-12-20",
                            125_000L,
                            "INR",
                            "acq_7f3a9c",
                            "A1B2C3",
                            new Card(CardBrand.VISA, "4242"),
                            null,
                            NOW);
            case REFUND_FAILED_V1 ->
                    new RefundFailedV1(
                            PublicIds.newId(IdPrefix.REFUND),
                            PAYMENT,
                            40_000,
                            "INR",
                            "refund_not_allowed",
                            NOW);
            case REFUND_PAYMENT_V1 ->
                    new RefundPaymentV1(PAYMENT, REFUND_1, CAPTURE_1, 40_000, "INR");
            case REFUND_SUCCEEDED_REPLY_V1 ->
                    new RefundSucceededReplyV1(
                            PAYMENT, REFUND_1, 40_000, "INR", "acq_refd_1", Via.REQUEST);
            case REFUND_FAILED_REPLY_V1 ->
                    new RefundFailedReplyV1(PAYMENT, REFUND_1, "refund_not_allowed", Via.INQUIRY);
            case MERCHANT_REGISTERED_V1 ->
                    new MerchantRegisteredV1(MERCHANT, MerchantStatus.ACTIVE, NOW);
            case API_KEY_CREATED_V1 -> new ApiKeyCreatedV1(API_KEY, "7QX2M9KD4HZT", NOW);
            case API_KEY_REVOKED_V1 -> new ApiKeyRevokedV1(API_KEY, "7QX2M9KD4HZT", NOW);
            case LEDGER_ENTRY_POSTED_V1 ->
                    new LedgerEntryPostedV1(
                            PublicIds.newId(IdPrefix.JOURNAL_ENTRY),
                            LedgerEntryType.PAYMENT_CAPTURE,
                            PAYMENT,
                            "INR",
                            100_000,
                            2_000,
                            98_000,
                            List.of(
                                    new LedgerLine(
                                            "acquirer_receivable:INR:test",
                                            LedgerDirection.DEBIT,
                                            100_000),
                                    new LedgerLine(
                                            "merchant_payable:" + MERCHANT + ":INR:test",
                                            LedgerDirection.CREDIT,
                                            98_000),
                                    new LedgerLine(
                                            "fee_revenue:INR:test", LedgerDirection.CREDIT, 2_000)),
                            NOW);
        };
    }

    static String producer(EventType type) {
        if (type.aggregateType() == AggregateType.MERCHANT
                || type.aggregateType() == AggregateType.API_KEY) {
            return "merchant-service";
        }
        if (type.topic() == Topics.LEDGER_EVENTS) {
            return "ledger-service";
        }
        if (type.topic() == Topics.RECONCILIATION_EVENTS) {
            return "reconciliation-service";
        }
        return type.topic() == Topics.AUTHORIZATION_REPLIES
                ? "authorization-service"
                : "payment-service";
    }

    static EventEnvelope envelope(EventType type) {
        return envelope(payload(type));
    }

    static EventEnvelope envelope(EventPayload payload) {
        boolean merchantEvent = payload.eventType().aggregateType() == AggregateType.MERCHANT;
        return EventEnvelope.builder(payload)
                .aggregateVersion(3)
                .merchantId(merchantEvent ? payload.aggregateId() : MERCHANT)
                .livemode(merchantEvent ? null : Boolean.FALSE)
                .occurredAt(NOW)
                .producer(producer(payload.eventType()))
                .correlationId(PublicIds.newId(IdPrefix.REQUEST))
                .causationId(null)
                .build();
    }
}
