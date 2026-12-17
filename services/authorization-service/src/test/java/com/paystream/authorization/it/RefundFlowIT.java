package com.paystream.authorization.it;

import static org.assertj.core.api.Assertions.assertThat;

import com.paystream.authorization.support.AbstractAuthorizationIT;
import com.paystream.common.id.IdPrefix;
import com.paystream.common.id.PublicIds;
import com.paystream.events.EventEnvelope;
import com.paystream.events.authorization.AcquirerOperation;
import com.paystream.events.authorization.AcquirerRequestIds;
import com.paystream.events.authorization.AuthorizePaymentV1;
import com.paystream.events.authorization.CapturePaymentV1;
import com.paystream.events.authorization.CaptureSucceededV1;
import com.paystream.events.authorization.InquireStatusV1;
import com.paystream.events.authorization.OperationOutcomeUnknownV1;
import com.paystream.events.authorization.PaymentMethod;
import com.paystream.events.authorization.RefundFailedReplyV1;
import com.paystream.events.authorization.RefundPaymentV1;
import com.paystream.events.authorization.RefundSucceededReplyV1;
import com.paystream.events.authorization.UnknownOutcomeReason;
import com.paystream.events.authorization.Via;
import com.paystream.events.payment.PaymentMethodType;
import org.junit.jupiter.api.Test;

/**
 * Phase 9b: refunds at the (simulated) bank, design §2.5. A refund is one more money operation, so
 * Phase 7's rule holds for it too: <b>one request id, at most one POST</b>.
 */
class RefundFlowIT extends AbstractAuthorizationIT {

    /** Authorized and captured 125,000 at the simulator, through this service. */
    private String captured(String token) {
        String payment = PublicIds.newId(IdPrefix.PAYMENT);
        EventEnvelope auth =
                command(
                        new AuthorizePaymentV1(
                                payment,
                                id(payment, AcquirerOperation.AUTHORIZE, 1),
                                125_000,
                                "INR",
                                new PaymentMethod(PaymentMethodType.CARD, token)));
        publish(auth);
        replyTo(auth);
        EventEnvelope capture =
                command(
                        new CapturePaymentV1(
                                payment,
                                id(payment, AcquirerOperation.CAPTURE, 1),
                                id(payment, AcquirerOperation.AUTHORIZE, 1),
                                125_000,
                                "INR"));
        publish(capture);
        assertThat(replyTo(capture).data()).isInstanceOf(CaptureSucceededV1.class);
        return payment;
    }

    private static String id(String payment, AcquirerOperation op, int n) {
        return AcquirerRequestIds.of(payment, op, n);
    }

    private static RefundPaymentV1 refund(String payment, int n, long amount) {
        return new RefundPaymentV1(
                payment,
                id(payment, AcquirerOperation.REFUND, n),
                id(payment, AcquirerOperation.CAPTURE, 1),
                amount,
                "INR");
    }

    @Test
    void aRefundSucceedsAndEchoesTheCommand() {
        String payment = captured("tok_visa");
        EventEnvelope cmd = command(refund(payment, 1, 40_000));

        publish(cmd);
        EventEnvelope reply = replyTo(cmd);

        var r = (RefundSucceededReplyV1) reply.data();
        assertThat(r.acquirerRequestId()).isEqualTo(payment + ":refund:1");
        assertThat(r.amountRefunded()).isEqualTo(40_000);
        assertThat(r.currency()).isEqualTo("INR");
        assertThat(r.acquirerReference()).startsWith("acq_");
        assertThat(r.via()).isEqualTo(Via.REQUEST);
        assertThat(reply.causationId()).isEqualTo(cmd.eventId());
        assertThat(reply.aggregateVersion()).isEqualTo(cmd.aggregateVersion());
        assertThat(attemptStatus(payment + ":refund:1")).isEqualTo("SUCCEEDED");
    }

    @Test
    void theBankRefusesARefund() {
        String payment = captured("tok_refund_declined");
        EventEnvelope cmd = command(refund(payment, 1, 40_000));

        publish(cmd);

        var r = (RefundFailedReplyV1) replyTo(cmd).data();
        assertThat(r.failureCode()).isEqualTo("refund_not_allowed");
        assertThat(r.via()).isEqualTo(Via.REQUEST);
        assertThat(attemptStatus(payment + ":refund:1")).isEqualTo("DECLINED");
    }

    /** Defence in depth (§2.5): if Paystream's reservation ever failed, the bank still says no. */
    @Test
    void theBankKeepsItsOwnOverRefundRule() {
        String payment = captured("tok_visa");
        EventEnvelope first = command(refund(payment, 1, 80_000));
        EventEnvelope second = command(refund(payment, 2, 50_000));

        publish(first);
        assertThat(replyTo(first).data()).isInstanceOf(RefundSucceededReplyV1.class);
        publish(second);

        var r = (RefundFailedReplyV1) replyTo(second).data();
        assertThat(r.failureCode()).isEqualTo("refund_exceeds_captured");
    }

    @Test
    void aTimedOutRefundIsFoundByTheInquiryAndNeverPostedTwice() {
        String payment = captured("tok_refund_timeout");
        String refundId = payment + ":refund:1";
        EventEnvelope cmd = command(refund(payment, 1, 40_000));

        publish(cmd);
        var unknown = (OperationOutcomeUnknownV1) replyTo(cmd).data();
        assertThat(unknown.operation()).isEqualTo(AcquirerOperation.REFUND);
        assertThat(unknown.reason()).isEqualTo(UnknownOutcomeReason.TIMEOUT);
        assertThat(attemptStatus(refundId)).isEqualTo("UNKNOWN");

        EventEnvelope inquiry =
                command(new InquireStatusV1(payment, AcquirerOperation.REFUND, refundId));
        publish(inquiry);
        var found = (RefundSucceededReplyV1) replyTo(inquiry).data();

        assertThat(found.via()).isEqualTo(Via.INQUIRY);
        assertThat(found.amountRefunded()).isEqualTo(40_000);
        assertThat(attemptStatus(refundId)).isEqualTo("SUCCEEDED");
        assertThat(SIMULATOR.calls(refundId)).isEqualTo(1);

        // a redelivered refund command after that: answered from the row, still one POST
        EventEnvelope again = command(refund(payment, 1, 40_000));
        publish(again);
        assertThat(replyTo(again).data()).isInstanceOf(RefundSucceededReplyV1.class);
        assertThat(SIMULATOR.calls(refundId)).isEqualTo(1);
    }
}
