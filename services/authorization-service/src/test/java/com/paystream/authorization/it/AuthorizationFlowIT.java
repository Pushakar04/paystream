package com.paystream.authorization.it;

import static org.assertj.core.api.Assertions.assertThat;

import com.paystream.authorization.infrastructure.CommandTopics;
import com.paystream.authorization.support.AbstractAuthorizationIT;
import com.paystream.common.id.IdPrefix;
import com.paystream.common.id.PublicIds;
import com.paystream.events.EventEnvelope;
import com.paystream.events.authorization.AcquirerOperation;
import com.paystream.events.authorization.AcquirerRequestIds;
import com.paystream.events.authorization.AuthorizationApprovedV1;
import com.paystream.events.authorization.AuthorizationDeclinedV1;
import com.paystream.events.authorization.AuthorizePaymentV1;
import com.paystream.events.authorization.CaptureFailedV1;
import com.paystream.events.authorization.CapturePaymentV1;
import com.paystream.events.authorization.CaptureSucceededV1;
import com.paystream.events.authorization.InquireStatusV1;
import com.paystream.events.authorization.OperationFailedV1;
import com.paystream.events.authorization.OperationFailureCode;
import com.paystream.events.authorization.OperationOutcomeUnknownV1;
import com.paystream.events.authorization.PaymentMethod;
import com.paystream.events.authorization.UnknownOutcomeReason;
import com.paystream.events.authorization.Via;
import com.paystream.events.authorization.VoidAuthorizationV1;
import com.paystream.events.authorization.VoidSucceededV1;
import com.paystream.events.payment.CardBrand;
import com.paystream.events.payment.PaymentMethodType;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

/**
 * Design §2.5 and failure scenarios F7-a..d against the real simulator. The rule every test checks
 * in some way: <b>one operation, at most one POST</b> ({@code SIMULATOR.calls}).
 */
class AuthorizationFlowIT extends AbstractAuthorizationIT {

    @Test
    void approvedReplyEchoesTheCommandEnvelope() {
        String payment = newPayment();
        EventEnvelope cmd = command(authorize(payment, "tok_mastercard"));

        publish(cmd);
        EventEnvelope reply = replyTo(cmd);

        var approved = (AuthorizationApprovedV1) reply.data();
        assertThat(approved.via()).isEqualTo(Via.REQUEST);
        assertThat(approved.amountAuthorized()).isEqualTo(125_000);
        assertThat(approved.currency()).isEqualTo("INR");
        assertThat(approved.card().brand()).isEqualTo(CardBrand.MASTERCARD);
        assertThat(approved.card().last4()).isEqualTo("4444");
        assertThat(reply.causationId()).isEqualTo(cmd.eventId()); // the saga's correlation (P7-2)
        assertThat(reply.correlationId()).isEqualTo(cmd.correlationId());
        assertThat(reply.merchantId()).isEqualTo(cmd.merchantId());
        assertThat(reply.livemode()).isEqualTo(cmd.livemode());
        assertThat(reply.aggregateVersion()).isEqualTo(cmd.aggregateVersion());
        assertThat(reply.producer()).isEqualTo("authorization-service");
        assertThat(attemptStatus(authorizeId(payment))).isEqualTo("SUCCEEDED");
        assertThat(SIMULATOR.calls(authorizeId(payment))).isEqualTo(1);
    }

    @Test
    void declined() {
        String payment = newPayment();
        EventEnvelope cmd = command(authorize(payment, "tok_decline_insufficient_funds"));

        publish(cmd);

        var declined = (AuthorizationDeclinedV1) replyTo(cmd).data();
        assertThat(declined.declineCode()).isEqualTo("insufficient_funds");
        assertThat(attemptStatus(authorizeId(payment))).isEqualTo("DECLINED");
    }

    /** §2.5: a redelivered command (or a resend) is answered from the row, never POSTed again. */
    @Test
    void aSecondCommandForTheSameRequestIsAnsweredWithoutASecondPost() {
        String payment = newPayment();
        EventEnvelope first = command(authorize(payment, "tok_visa"));
        EventEnvelope again = command(authorize(payment, "tok_visa")); // new event_id, same request

        publish(first);
        var a = (AuthorizationApprovedV1) replyTo(first).data();
        publish(again);
        EventEnvelope second = replyTo(again);
        var b = (AuthorizationApprovedV1) second.data();

        assertThat(b.authorizationCode()).isEqualTo(a.authorizationCode());
        assertThat(second.causationId()).isEqualTo(again.eventId());
        assertThat(SIMULATOR.calls(authorizeId(payment))).isEqualTo(1);
    }

    /** F7-a, the double-charge timeline of §1.1: approved at the bank, timed out here. */
    @Test
    void timeoutThenSuccessIsUnknownThenTheInquiryFindsTheApproval() {
        String payment = newPayment();
        EventEnvelope cmd = command(authorize(payment, "tok_timeout_then_success"));

        publish(cmd);
        var unknown = (OperationOutcomeUnknownV1) replyTo(cmd).data();
        assertThat(unknown.reason()).isEqualTo(UnknownOutcomeReason.TIMEOUT);
        assertThat(attemptStatus(authorizeId(payment))).isEqualTo("UNKNOWN");

        EventEnvelope inquiry = command(inquire(payment, AcquirerOperation.AUTHORIZE));
        publish(inquiry);
        var approved = (AuthorizationApprovedV1) replyTo(inquiry).data();

        assertThat(approved.via()).isEqualTo(Via.INQUIRY);
        assertThat(attemptStatus(authorizeId(payment))).isEqualTo("SUCCEEDED");
        assertThat(SIMULATOR.calls(authorizeId(payment))).isEqualTo(1); // never re-POSTed
    }

    /** F7-b with the §2.5 age rule: NOT_FOUND is "not yet" until not-found-after (3 s here). */
    @Test
    void notProcessedIsConcludedOnlyOnceTheRequestIsOldEnough() throws Exception {
        String payment = newPayment();
        EventEnvelope cmd = command(authorize(payment, "tok_timeout_not_processed"));
        publish(cmd);
        assertThat(((OperationOutcomeUnknownV1) replyTo(cmd).data()).reason())
                .isEqualTo(UnknownOutcomeReason.TIMEOUT);

        EventEnvelope early = command(inquire(payment, AcquirerOperation.AUTHORIZE));
        publish(early);
        assertThat(((OperationOutcomeUnknownV1) replyTo(early).data()).reason())
                .isEqualTo(UnknownOutcomeReason.NOT_FOUND_YET);

        Thread.sleep(3_000);
        EventEnvelope late = command(inquire(payment, AcquirerOperation.AUTHORIZE));
        publish(late);
        var failed = (OperationFailedV1) replyTo(late).data();

        assertThat(failed.failureCode()).isEqualTo(OperationFailureCode.NOT_PROCESSED);
        assertThat(attemptStatus(authorizeId(payment))).isEqualTo("FAILED");
        assertThat(SIMULATOR.calls(authorizeId(payment))).isEqualTo(1);
    }

    @Test
    void a5xxIsUnknownBecauseTheBankMayHaveProcessedIt() {
        String payment = newPayment();
        EventEnvelope cmd = command(authorize(payment, "tok_error_after_processing"));

        publish(cmd);
        assertThat(((OperationOutcomeUnknownV1) replyTo(cmd).data()).reason())
                .isEqualTo(UnknownOutcomeReason.ACQUIRER_5XX);

        EventEnvelope inquiry = command(inquire(payment, AcquirerOperation.AUTHORIZE));
        publish(inquiry);
        assertThat(replyTo(inquiry).data()).isInstanceOf(AuthorizationApprovedV1.class);
    }

    /**
     * F7-d: the POST went out, then the service died before TX2. The redelivered command finds a
     * PENDING row and inquires: the bank's approval is found, and nothing is POSTed again.
     */
    @Test
    void aCrashBetweenTx1AndTx2IsResolvedByInquiryNotByAnotherPost() {
        String payment = newPayment();
        String requestId = authorizeId(payment);
        SIMULATOR.post(
                "/authorize",
                "{\"request_id\":\"%s\",\"amount\":125000,\"currency\":\"INR\",\"token\":\"tok_visa\"}"
                        .formatted(requestId)); // "our" POST, sent just before the crash
        jdbc.update(
                "INSERT INTO authorization_attempts (id, acquirer_request_id, payment_id,"
                        + " merchant_id, operation, amount, currency, status, first_sent_at,"
                        + " created_at, updated_at) VALUES (UNHEX(REPLACE(UUID(), '-', '')), ?,"
                        + " UNHEX(REPLACE(UUID(), '-', '')), UNHEX(REPLACE(UUID(), '-', '')),"
                        + " 'AUTHORIZE', 125000, 'INR', 'PENDING', NOW(6), NOW(6), NOW(6))",
                requestId);

        EventEnvelope redelivered = command(authorize(payment, "tok_visa"));
        publish(redelivered);
        var approved = (AuthorizationApprovedV1) replyTo(redelivered).data();

        assertThat(approved.via()).isEqualTo(Via.INQUIRY);
        assertThat(SIMULATOR.calls(requestId)).isEqualTo(1);
    }

    @Test
    void captureThenVoidIsDeclinedByTheBank() {
        String payment = newPayment();
        EventEnvelope auth = command(authorize(payment, "tok_visa"));
        publish(auth);
        replyTo(auth);

        EventEnvelope capture = command(capture(payment, 100_000));
        publish(capture);
        var captured = (CaptureSucceededV1) replyTo(capture).data();
        assertThat(captured.amountCaptured()).isEqualTo(100_000);

        // There is no "void declined" reply: it is an OperationFailed the saga must alert on (7d).
        EventEnvelope voidCmd = command(voidAuthorization(payment));
        publish(voidCmd);
        var failed = (OperationFailedV1) replyTo(voidCmd).data();
        assertThat(failed.failureCode()).isEqualTo(OperationFailureCode.ACQUIRER_REJECTED_REQUEST);
        assertThat(
                        jdbc.queryForObject(
                                "SELECT outcome_code FROM authorization_attempts WHERE"
                                        + " acquirer_request_id = ?",
                                String.class,
                                voidId(payment)))
                .isEqualTo("already_captured");
    }

    @Test
    void voidThenCaptureIsRefused() {
        String payment = newPayment();
        EventEnvelope auth = command(authorize(payment, "tok_visa"));
        publish(auth);
        replyTo(auth);

        EventEnvelope voidCmd = command(voidAuthorization(payment));
        publish(voidCmd);
        assertThat(replyTo(voidCmd).data()).isInstanceOf(VoidSucceededV1.class);

        EventEnvelope capture = command(capture(payment, 125_000));
        publish(capture);
        assertThat(((CaptureFailedV1) replyTo(capture).data()).failureCode())
                .isEqualTo("authorization_voided");
    }

    /** TX1 always comes before the POST: no row means we never sent it. */
    @Test
    void anInquiryAboutARequestNeverSentIsNotProcessed() {
        String payment = newPayment();
        EventEnvelope inquiry = command(inquire(payment, AcquirerOperation.AUTHORIZE));

        publish(inquiry);

        assertThat(((OperationFailedV1) replyTo(inquiry).data()).failureCode())
                .isEqualTo(OperationFailureCode.NOT_PROCESSED);
        assertThat(SIMULATOR.calls(authorizeId(payment))).isZero();
    }

    /** P7-8: poison goes to the dead-letter topic at once, and the partition moves on. */
    @Test
    void aMalformedCommandIsDeadLetteredAndTheNextCommandStillRuns() {
        String payment = newPayment();
        byte[] poison = "{not json".getBytes(StandardCharsets.UTF_8);

        publishRaw(payment, poison); // same key, so same partition as the next command
        EventEnvelope next = command(authorize(payment, "tok_visa"));
        publish(next);

        assertThat(replyTo(next).data()).isInstanceOf(AuthorizationApprovedV1.class);
        var dead = awaitRecords(CommandTopics.DLT, r -> payment.equals(r.key()));
        assertThat(dead.getFirst().value()).isEqualTo(poison);
    }

    /** The same request id for a different amount is a bug upstream: never answer it. */
    @Test
    void aReusedRequestIdForADifferentAmountIsDeadLettered() {
        String payment = newPayment();
        EventEnvelope first = command(authorize(payment, "tok_visa"));
        publish(first);
        replyTo(first);

        EventEnvelope different =
                command(
                        new AuthorizePaymentV1(
                                payment,
                                authorizeId(payment),
                                999,
                                "INR",
                                new PaymentMethod(PaymentMethodType.CARD, "tok_visa")));
        publish(different);

        var dead =
                awaitRecords(
                        CommandTopics.DLT,
                        r ->
                                new String(r.value(), StandardCharsets.UTF_8)
                                        .contains(different.eventId()));
        assertThat(dead).hasSize(1);
        assertThat(SIMULATOR.calls(authorizeId(payment))).isEqualTo(1);
    }

    // --- commands, as payment-service will build them -------------------------------------------

    private static String newPayment() {
        return PublicIds.newId(IdPrefix.PAYMENT);
    }

    private static String authorizeId(String payment) {
        return AcquirerRequestIds.of(payment, AcquirerOperation.AUTHORIZE, 1);
    }

    private static String voidId(String payment) {
        return AcquirerRequestIds.of(payment, AcquirerOperation.VOID, 1);
    }

    private static AuthorizePaymentV1 authorize(String payment, String token) {
        return new AuthorizePaymentV1(
                payment,
                authorizeId(payment),
                125_000,
                "INR",
                new PaymentMethod(PaymentMethodType.CARD, token));
    }

    private static CapturePaymentV1 capture(String payment, long amount) {
        return new CapturePaymentV1(
                payment,
                AcquirerRequestIds.of(payment, AcquirerOperation.CAPTURE, 1),
                authorizeId(payment),
                amount,
                "INR");
    }

    private static VoidAuthorizationV1 voidAuthorization(String payment) {
        return new VoidAuthorizationV1(payment, voidId(payment), authorizeId(payment));
    }

    private static InquireStatusV1 inquire(String payment, AcquirerOperation operation) {
        return new InquireStatusV1(
                payment, operation, AcquirerRequestIds.of(payment, operation, 1));
    }
}
