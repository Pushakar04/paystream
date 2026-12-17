package com.paystream.payment.resolution;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.paystream.common.id.IdPrefix;
import com.paystream.common.id.PublicIds;
import com.paystream.events.authorization.AcquirerOperation;
import com.paystream.events.authorization.AcquirerRequestIds;
import com.paystream.events.authorization.AuthorizationApprovedV1;
import com.paystream.events.authorization.AuthorizationDeclinedV1;
import com.paystream.events.authorization.CaptureFailedV1;
import com.paystream.events.authorization.CaptureSucceededV1;
import com.paystream.events.authorization.Card;
import com.paystream.events.authorization.OperationFailedV1;
import com.paystream.events.authorization.OperationFailureCode;
import com.paystream.events.authorization.Via;
import com.paystream.events.authorization.VoidSucceededV1;
import com.paystream.events.payment.CardBrand;
import com.paystream.events.reconciliation.OutcomeResolvedV1;
import com.paystream.events.reconciliation.ResolvedOutcome;
import com.paystream.payment.saga.SagaViolationException;
import java.time.Instant;
import org.junit.jupiter.api.Test;

/** 9d: a file's answer, said in the words of the reply the saga already understands. */
class ResolutionsTest {

    private static final String PAY = PublicIds.newId(IdPrefix.PAYMENT);
    private static final Card CARD = new Card(CardBrand.VISA, "4242");

    private static OutcomeResolvedV1 resolved(
            AcquirerOperation op, ResolvedOutcome outcome, String decline) {
        boolean ok = outcome == ResolvedOutcome.SUCCEEDED;
        boolean money = ok && op != AcquirerOperation.VOID;
        boolean auth = ok && op == AcquirerOperation.AUTHORIZE;
        return new OutcomeResolvedV1(
                PAY,
                op,
                AcquirerRequestIds.of(PAY, op, 1),
                outcome,
                "2026-12-15",
                money ? 125_000L : null,
                money ? "INR" : null,
                ok ? "acq_1" : null,
                auth ? "A1B2C3" : null,
                auth ? CARD : null,
                decline,
                Instant.parse("2026-12-16T01:00:00Z"));
    }

    private static String key(AcquirerOperation op) {
        return AcquirerRequestIds.of(PAY, op, 1);
    }

    @Test
    void authorize() {
        assertThat(
                        Resolutions.answer(
                                resolved(
                                        AcquirerOperation.AUTHORIZE,
                                        ResolvedOutcome.SUCCEEDED,
                                        null)))
                .isEqualTo(
                        new AuthorizationApprovedV1(
                                PAY,
                                key(AcquirerOperation.AUTHORIZE),
                                125_000,
                                "INR",
                                "A1B2C3",
                                "acq_1",
                                CARD,
                                Via.INQUIRY));
        assertThat(
                        Resolutions.answer(
                                resolved(
                                        AcquirerOperation.AUTHORIZE,
                                        ResolvedOutcome.DECLINED,
                                        "do_not_honor")))
                .isEqualTo(
                        new AuthorizationDeclinedV1(
                                PAY,
                                key(AcquirerOperation.AUTHORIZE),
                                "do_not_honor",
                                Via.INQUIRY));
        assertThat(
                        Resolutions.answer(
                                resolved(
                                        AcquirerOperation.AUTHORIZE,
                                        ResolvedOutcome.DECLINED,
                                        null)))
                .isEqualTo(
                        new AuthorizationDeclinedV1(
                                PAY, key(AcquirerOperation.AUTHORIZE), "declined", Via.INQUIRY));
    }

    @Test
    void captureAndVoid() {
        assertThat(
                        Resolutions.answer(
                                resolved(
                                        AcquirerOperation.CAPTURE,
                                        ResolvedOutcome.SUCCEEDED,
                                        null)))
                .isEqualTo(
                        new CaptureSucceededV1(
                                PAY,
                                key(AcquirerOperation.CAPTURE),
                                125_000,
                                "INR",
                                "acq_1",
                                Via.INQUIRY));
        assertThat(
                        Resolutions.answer(
                                resolved(
                                        AcquirerOperation.CAPTURE, ResolvedOutcome.DECLINED, null)))
                .isEqualTo(
                        new CaptureFailedV1(
                                PAY,
                                key(AcquirerOperation.CAPTURE),
                                "capture_declined",
                                Via.INQUIRY));
        assertThat(
                        Resolutions.answer(
                                resolved(AcquirerOperation.VOID, ResolvedOutcome.SUCCEEDED, null)))
                .isEqualTo(new VoidSucceededV1(PAY, key(AcquirerOperation.VOID), Via.INQUIRY));
        assertThat(
                        Resolutions.answer(
                                resolved(AcquirerOperation.VOID, ResolvedOutcome.DECLINED, null)))
                .isEqualTo(
                        new OperationFailedV1(
                                PAY,
                                AcquirerOperation.VOID,
                                key(AcquirerOperation.VOID),
                                OperationFailureCode.ACQUIRER_REJECTED_REQUEST));
    }

    @Test
    void notProcessedIsTheSameAnswerForEveryOperation() {
        for (AcquirerOperation op :
                new AcquirerOperation[] {
                    AcquirerOperation.AUTHORIZE, AcquirerOperation.CAPTURE, AcquirerOperation.VOID
                }) {
            assertThat(Resolutions.answer(resolved(op, ResolvedOutcome.NOT_PROCESSED, null)))
                    .isEqualTo(
                            new OperationFailedV1(
                                    PAY, op, key(op), OperationFailureCode.NOT_PROCESSED));
        }
    }

    @Test
    void refundsGoToTheRefundProcessAndUnknownOutcomesAreNeverGuessed() {
        OutcomeResolvedV1 refund =
                resolved(AcquirerOperation.REFUND, ResolvedOutcome.NOT_PROCESSED, null);
        assertThat(Resolutions.isRefund(refund)).isTrue();
        assertThatThrownBy(() -> Resolutions.answer(refund))
                .isInstanceOf(SagaViolationException.class);
        assertThatThrownBy(() ->
                        Resolutions.answer(
                                resolved(
                                        AcquirerOperation.AUTHORIZE,
                                        ResolvedOutcome.UNKNOWN,
                                        null)))
                .isInstanceOf(SagaViolationException.class);
    }
}
