package com.paystream.events;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.paystream.common.id.IdPrefix;
import com.paystream.common.id.PublicIds;
import com.paystream.events.authorization.AcquirerOperation;
import com.paystream.events.authorization.AcquirerRequestIds;
import com.paystream.events.authorization.AuthorizePaymentV1;
import com.paystream.events.authorization.CapturePaymentV1;
import com.paystream.events.authorization.InquireStatusV1;
import com.paystream.events.authorization.OperationOutcomeUnknownV1;
import com.paystream.events.authorization.PaymentMethod;
import com.paystream.events.authorization.RefundPaymentV1;
import com.paystream.events.authorization.UnknownOutcomeReason;
import com.paystream.events.payment.CancellationReason;
import com.paystream.events.payment.PaymentCancelledV1;
import com.paystream.events.payment.PaymentExpiredV1;
import com.paystream.events.payment.PaymentMethodType;
import com.paystream.events.payment.PaymentStatus;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.node.ObjectNode;

/** Phase 7 rules that the generic contract tests don't express (§2.3, §5.3). */
class AuthorizationContractsTest {

    private final EventCodec codec = new EventCodec();
    private static final String PAYMENT = Fixtures.PAYMENT;

    // --- acquirer_request_id (P7-2)
    // ---------------------------------------------------------------

    @Test
    void acquirerRequestIdNamesPaymentOperationAndAttempt() {
        assertThat(AcquirerRequestIds.of(PAYMENT, AcquirerOperation.CAPTURE, 2))
                .isEqualTo(PAYMENT + ":capture:2");
    }

    @Test
    void anAcquirerRequestIdOfAnotherPaymentIsRefused() {
        String other = PublicIds.newId(IdPrefix.PAYMENT) + ":authorize:1";
        assertThatThrownBy(() -> new AuthorizePaymentV1(PAYMENT, other, 100, "INR", visa()))
                .hasMessageContaining("belongs to another payment");
    }

    @Test
    void anAcquirerRequestIdOfAnotherOperationIsRefused() {
        // A capture that points at a capture instead of the authorization it captures.
        assertThatThrownBy(() ->
                        new CapturePaymentV1(
                                PAYMENT, Fixtures.CAPTURE_1, Fixtures.CAPTURE_1, 100, "INR"))
                .hasMessageContaining("authorization_request_id must be for operation 'authorize'");
        assertThatThrownBy(() ->
                        new InquireStatusV1(PAYMENT, AcquirerOperation.VOID, Fixtures.CAPTURE_1))
                .hasMessageContaining("must be for operation 'void'");
    }

    @Test
    void attemptNumbersStartAtOne() {
        assertThatThrownBy(() -> AcquirerRequestIds.of(PAYMENT, AcquirerOperation.VOID, 0))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() ->
                        new InquireStatusV1(PAYMENT, AcquirerOperation.VOID, PAYMENT + ":void:01"))
                .hasMessageContaining("<payment_id>:<operation>:<attempt>");
    }

    /**
     * Tolerant reader: a reply about an operation this build doesn't know (it was "refund" until
     * Phase 9b taught the enum that word; "dispute" stands for the next one).
     */
    @Test
    void aNewerOperationIsReadAsUnknownAndStillDecodes() {
        ObjectNode event =
                (ObjectNode)
                        Schemas.tree(
                                codec.encode(
                                        Fixtures.envelope(EventType.OPERATION_OUTCOME_UNKNOWN_V1)));
        ((ObjectNode) event.get("data")).put("operation", "dispute");
        ((ObjectNode) event.get("data")).put("acquirer_request_id", PAYMENT + ":dispute:1");
        ((ObjectNode) event.get("data")).put("reason", "dns_failure");

        DecodeResult result = codec.decode(Schemas.JSON.writeValueAsBytes(event));

        var data = (OperationOutcomeUnknownV1) ((DecodeResult.Decoded) result).envelope().data();
        assertThat(data.operation()).isEqualTo(AcquirerOperation.UNKNOWN);
        assertThat(data.reason()).isEqualTo(UnknownOutcomeReason.UNKNOWN);
        assertThat(data.acquirerRequestId()).isEqualTo(PAYMENT + ":dispute:1");
    }

    @Test
    void refundIsAKnownOperationNow() {
        String id = AcquirerRequestIds.of(PAYMENT, AcquirerOperation.REFUND, 2);
        assertThat(id).isEqualTo(PAYMENT + ":refund:2");
        assertThatThrownBy(() ->
                        new RefundPaymentV1(
                                PAYMENT, PAYMENT + ":capture:1", PAYMENT + ":capture:1", 1, "INR"))
                .hasMessageContaining("must be for operation 'refund'");
        assertThatThrownBy(
                        () -> new RefundPaymentV1(PAYMENT, id, PAYMENT + ":authorize:1", 1, "INR"))
                .hasMessageContaining("capture_request_id must be for operation 'capture'");
    }

    // --- payment token: simulated, never a card number
    // ---------------------------------------------

    @Test
    void aCardNumberIsNeverAcceptedAsAToken() {
        assertThatThrownBy(() -> new PaymentMethod(PaymentMethodType.CARD, "tok_4111111111111111"))
                .hasMessageContaining("payment_method.token");
        assertThatThrownBy(() -> new PaymentMethod(PaymentMethodType.CARD, "4111111111111111"))
                .hasMessageContaining("payment_method.token");
        assertThat(new PaymentMethod(PaymentMethodType.CARD, "tok_timeout_then_success").token())
                .isEqualTo("tok_timeout_then_success");
    }

    @Test
    void nestedUnknownValuesAreNotWritten() {
        var payload =
                new AuthorizePaymentV1(
                        PAYMENT,
                        Fixtures.AUTHORIZE_1,
                        100,
                        "INR",
                        new PaymentMethod(PaymentMethodType.UNKNOWN, "tok_visa"));

        assertThatThrownBy(() -> codec.encode(Fixtures.envelope(payload)))
                .hasMessageContaining("paymentMethod.type must not be UNKNOWN");
    }

    // --- previous_status (r2)
    // ----------------------------------------------------------------------

    @Test
    void previousStatusIsLeftOutWhenNullSoR1ReadersSeeTheOldShape() {
        var payload =
                new PaymentExpiredV1(
                        PAYMENT, PaymentStatus.EXPIRED, 100, "INR", Fixtures.NOW, null);

        var data = Schemas.tree(codec.encode(Fixtures.envelope(payload))).get("data");

        assertThat(data.has("previous_status")).isFalse();
        assertThat(Schemas.validate(Schemas.latest("payment.expired", 1), data)).isEmpty();
    }

    @Test
    void anR1MessageDecodesWithNoPreviousStatus() {
        var r1 =
                ContractFiles.samples().stream()
                        .filter(s -> s.eventType().equals("payment.cancelled") && s.revision() == 1)
                        .findFirst()
                        .orElseThrow();

        var data =
                (PaymentCancelledV1)
                        ((DecodeResult.Decoded) codec.decode(r1.bytes())).envelope().data();

        assertThat(data.previousStatus()).isNull();
        assertThat(data.cancellationReason()).isEqualTo(CancellationReason.REQUESTED_BY_CUSTOMER);
    }

    /** An old reader (r1 schema) accepts what we write now: forward compatibility of r2. */
    @Test
    void captureFailedIsAnUnknownReasonToAnR1Reader() {
        var r1 =
                Schemas.revisions("payment.cancelled", 1).stream()
                        .filter(s -> s.revision() == 1)
                        .findFirst()
                        .orElseThrow();
        var payload =
                new PaymentCancelledV1(
                        PAYMENT,
                        PaymentStatus.CANCELLED,
                        100,
                        "INR",
                        CancellationReason.CAPTURE_FAILED,
                        Fixtures.NOW,
                        PaymentStatus.CAPTURE_PENDING);
        var data = Schemas.tree(codec.encode(Fixtures.envelope(payload))).get("data");

        // r1's closed enum list says no, which is why readers are tolerant (open enums, Phase 5):
        // the codec maps the value to UNKNOWN instead of failing. The schema tells the truth.
        assertThat(Schemas.validate(r1, data)).isNotEmpty();
        assertThat(Schemas.validate(Schemas.latest("payment.cancelled", 1), data)).isEmpty();
    }

    private static PaymentMethod visa() {
        return new PaymentMethod(PaymentMethodType.CARD, "tok_visa");
    }
}
