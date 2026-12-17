package com.paystream.authorization.it;

import static org.assertj.core.api.Assertions.assertThat;

import com.paystream.authorization.support.AbstractAuthorizationIT;
import com.paystream.common.id.IdPrefix;
import com.paystream.common.id.PublicIds;
import com.paystream.events.EventEnvelope;
import com.paystream.events.EventPayload;
import com.paystream.events.authorization.AcquirerOperation;
import com.paystream.events.authorization.AcquirerRequestIds;
import com.paystream.events.authorization.AuthorizationApprovedV1;
import com.paystream.events.authorization.AuthorizePaymentV1;
import com.paystream.events.authorization.InquireStatusV1;
import com.paystream.events.authorization.OperationFailedV1;
import com.paystream.events.authorization.OperationFailureCode;
import com.paystream.events.authorization.OperationOutcomeUnknownV1;
import com.paystream.events.authorization.PaymentMethod;
import com.paystream.events.authorization.UnknownOutcomeReason;
import com.paystream.events.authorization.Via;
import com.paystream.events.payment.PaymentMethodType;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * The Phase 11 fault suite, acquirer rows (design §8: F11-a, F11-b, F11-c): the whole service, real
 * Kafka and MySQL, the real simulator, and Toxiproxy between the service and the simulator. The IT
 * breakers are production's rules, smaller: window 10, minimum 5, 50 %, open for 2 s, 2 probes.
 */
@Tag("fault")
class AcquirerFaultIT extends AbstractAuthorizationIT {

    /**
     * F11-a: the bank answers after our read timeout. Unknown, one POST, the inquiry settles it.
     */
    @Test
    void aSlowBankIsUnknownAndIsNeverPostedTwice() {
        ACQUIRER.latency(Duration.ofMillis(1500)); // read timeout is 1 s
        String payment = newPayment();
        EventEnvelope cmd = command(authorize(payment));

        publish(cmd);
        var unknown = (OperationOutcomeUnknownV1) replyTo(cmd).data();

        assertThat(unknown.reason()).isEqualTo(UnknownOutcomeReason.TIMEOUT);
        ACQUIRER.heal();
        EventEnvelope inquiry = command(inquire(payment));
        publish(inquiry);
        var approved = (AuthorizationApprovedV1) replyTo(inquiry).data();
        assertThat(approved.via()).isEqualTo(Via.INQUIRY);
        assertThat(SIMULATOR.calls(authorizeId(payment))).isEqualTo(1);
    }

    /**
     * F11-b: the bank is down. The first calls fail the slow way; then the breaker opens and the
     * rest fail in no time without a byte sent ("never sent": FAILED, so the payment fails and the
     * merchant can retry). After open-for, probes go through, and the bank being back closes it.
     */
    @Test
    void aBankThatIsDownOpensTheBreakerThenProbesCloseItWhenItIsBack() throws Exception {
        ACQUIRER.down();
        for (int i = 0; i < 5; i++) {
            EventEnvelope cmd = command(authorize(newPayment()));
            publish(cmd);
            EventPayload reply = replyTo(cmd).data();
            // through Docker's port mapping a dead proxy looks like a dropped connection
            // ("maybe sent"); with nothing listening at all it would be "never sent"
            assertThat(reply)
                    .isInstanceOfAny(OperationOutcomeUnknownV1.class, OperationFailedV1.class);
        }
        assertThat(resilience.operations().getState()).isEqualTo(CircuitBreaker.State.OPEN);

        String shortCircuited = newPayment();
        EventEnvelope cmd = command(authorize(shortCircuited));
        long start = System.nanoTime();
        publish(cmd);
        var failed = (OperationFailedV1) replyTo(cmd).data();
        assertThat(failed.failureCode()).isEqualTo(OperationFailureCode.ACQUIRER_UNREACHABLE);
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(1));
        assertThat(SIMULATOR.calls(authorizeId(shortCircuited))).isZero(); // nothing reached it
        assertThat(attemptStatus(authorizeId(shortCircuited))).isEqualTo("FAILED");

        ACQUIRER.heal();
        Thread.sleep(2_100); // open-for
        List<EventEnvelope> probes = new ArrayList<>();
        for (int i = 0; i < 2; i++) {
            EventEnvelope probe = command(authorize(newPayment()));
            publish(probe);
            probes.add(probe);
        }
        for (EventEnvelope probe : probes) {
            assertThat(replyTo(probe).data()).isInstanceOf(AuthorizationApprovedV1.class);
        }
        assertThat(resilience.operations().getState()).isEqualTo(CircuitBreaker.State.CLOSED);
    }

    /**
     * F11-c: the bank's status API is broken, its payment API is not (P11-2). Inquiries fail and
     * open the status breaker; authorizations keep working; an inquiry while it is open is "still
     * unknown", never FAILED.
     */
    @Test
    void aBrokenStatusApiOpensOnlyTheStatusBreaker() {
        String unknownPayment = newPayment();
        EventEnvelope slow = command(authorize(unknownPayment, "tok_timeout_then_success"));
        publish(slow);
        assertThat(replyTo(slow).data()).isInstanceOf(OperationOutcomeUnknownV1.class);
        SIMULATOR.statusOutage(true);

        for (int i = 0; i < 5; i++) {
            EventEnvelope inquiry = command(inquire(unknownPayment));
            publish(inquiry);
            var unknown = (OperationOutcomeUnknownV1) replyTo(inquiry).data();
            assertThat(unknown.reason()).isEqualTo(UnknownOutcomeReason.ACQUIRER_5XX);
        }

        assertThat(resilience.status().getState()).isEqualTo(CircuitBreaker.State.OPEN);
        assertThat(resilience.operations().getState()).isEqualTo(CircuitBreaker.State.CLOSED);
        EventEnvelope fine = command(authorize(newPayment()));
        publish(fine);
        assertThat(replyTo(fine).data()).isInstanceOf(AuthorizationApprovedV1.class);
        EventEnvelope whileOpen = command(inquire(unknownPayment));
        publish(whileOpen);
        assertThat(((OperationOutcomeUnknownV1) replyTo(whileOpen).data()).reason())
                .isEqualTo(UnknownOutcomeReason.ACQUIRER_UNREACHABLE);
        assertThat(attemptStatus(authorizeId(unknownPayment))).isEqualTo("UNKNOWN");
    }

    // --- commands, as payment-service builds them ---------------------------------------------

    private static String newPayment() {
        return PublicIds.newId(IdPrefix.PAYMENT);
    }

    private static String authorizeId(String payment) {
        return AcquirerRequestIds.of(payment, AcquirerOperation.AUTHORIZE, 1);
    }

    private static AuthorizePaymentV1 authorize(String payment) {
        return authorize(payment, "tok_visa");
    }

    private static AuthorizePaymentV1 authorize(String payment, String token) {
        return new AuthorizePaymentV1(
                payment,
                authorizeId(payment),
                125_000,
                "INR",
                new PaymentMethod(PaymentMethodType.CARD, token));
    }

    private static InquireStatusV1 inquire(String payment) {
        return new InquireStatusV1(payment, AcquirerOperation.AUTHORIZE, authorizeId(payment));
    }
}
