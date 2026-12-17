package com.paystream.recon.projection;

import static org.assertj.core.api.Assertions.assertThat;

import com.paystream.common.id.IdPrefix;
import com.paystream.common.id.PublicIds;
import com.paystream.events.EventEnvelope;
import com.paystream.events.authorization.AcquirerOperation;
import com.paystream.events.payment.CaptureMethod;
import com.paystream.events.payment.PaymentCreatedV1;
import com.paystream.events.payment.PaymentMethodType;
import com.paystream.events.payment.PaymentStatus;
import com.paystream.recon.projection.Fact.MovementKind;
import com.paystream.recon.projection.Fact.OurStatus;
import com.paystream.recon.support.TestEvents;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import org.junit.jupiter.api.Test;

class ProjectionsTest {

    static final Instant AT = Instant.parse("2030-01-10T23:59:59.900Z");
    final TestEvents p = new TestEvents();

    private Fact main(EventEnvelope e) {
        List<Fact> facts = Projections.facts(e);
        assertThat(facts).hasSize(2);
        assertThat(facts.getFirst())
                .isEqualTo(
                        new Fact.Payment(
                                PublicIds.decode(IdPrefix.PAYMENT, p.payment),
                                PublicIds.decode(IdPrefix.MERCHANT, p.merchant),
                                false));
        return facts.get(1);
    }

    @Test
    void aReplyIsOurOutcomeOfOneRequestDatedByItsDay() {
        Fact.Operation op = (Fact.Operation) main(p.captureSucceeded(125_000, AT));

        assertThat(op.requestId()).isEqualTo(p.request("capture", 1));
        assertThat(op.operation()).isEqualTo("capture");
        assertThat(op.status()).isEqualTo(OurStatus.SUCCEEDED);
        assertThat(op.amount()).isEqualTo(125_000);
        assertThat(op.businessDate()).isEqualTo(LocalDate.parse("2030-01-10")); // UTC date
    }

    @Test
    void declinesAndUnknownsCarryNoAmount() {
        assertThat(((Fact.Operation) main(p.declined(AT))).status()).isEqualTo(OurStatus.DECLINED);
        Fact.Operation unknown = (Fact.Operation) main(p.unknown(AcquirerOperation.REFUND, 2, AT));
        assertThat(unknown.status()).isEqualTo(OurStatus.UNKNOWN);
        assertThat(unknown.operation()).isEqualTo("refund");
        assertThat(unknown.amount()).isNull();
    }

    @Test
    void moneyMovementsAreKeyedByPaymentOrRefund() {
        String refund = PublicIds.newId(IdPrefix.REFUND);

        Fact.Movement capture = (Fact.Movement) main(p.captured(125_000, AT));
        Fact.Movement refunded = (Fact.Movement) main(p.refundSucceeded(refund, 1, 40_000, AT));

        assertThat(capture.kind()).isEqualTo(MovementKind.CAPTURE);
        assertThat(capture.reference()).isEqualTo(PublicIds.decode(IdPrefix.PAYMENT, p.payment));
        assertThat(capture.requestId()).isNull(); // payment.captured doesn't name its request
        assertThat(refunded.kind()).isEqualTo(MovementKind.REFUND);
        assertThat(refunded.reference()).isEqualTo(PublicIds.decode(IdPrefix.REFUND, refund));
        assertThat(refunded.requestId()).isEqualTo(p.request("refund", 1));
    }

    @Test
    void ledgerEntriesAreKeyedByPaymentOrRefund() {
        String refund = PublicIds.newId(IdPrefix.REFUND);

        Fact.Posting capture = (Fact.Posting) main(p.capturePosted(125_000, AT));
        Fact.Posting refunded = (Fact.Posting) main(p.refundPosted(refund, 40_000, AT));

        assertThat(capture.entryType()).isEqualTo("PAYMENT_CAPTURE");
        assertThat(capture.reference()).isEqualTo(PublicIds.decode(IdPrefix.PAYMENT, p.payment));
        assertThat(refunded.entryType()).isEqualTo("PAYMENT_REFUND");
        assertThat(refunded.reference()).isEqualTo(PublicIds.decode(IdPrefix.REFUND, refund));
    }

    @Test
    void otherEventsTellReconciliationNothing() {
        EventEnvelope created =
                EventEnvelope.builder(
                                new PaymentCreatedV1(
                                        p.payment,
                                        PaymentStatus.CREATED,
                                        125_000,
                                        "INR",
                                        CaptureMethod.AUTOMATIC,
                                        PaymentMethodType.CARD,
                                        AT.plusSeconds(86_400),
                                        AT))
                        .aggregateVersion(0)
                        .merchantId(p.merchant)
                        .livemode(false)
                        .occurredAt(AT)
                        .producer("payment-service")
                        .correlationId(PublicIds.newId(IdPrefix.REQUEST))
                        .build();

        assertThat(Projections.facts(created)).isEmpty();
    }
}
