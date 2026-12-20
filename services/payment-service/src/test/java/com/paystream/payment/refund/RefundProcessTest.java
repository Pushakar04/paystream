package com.paystream.payment.refund;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.paystream.common.error.PaystreamException;
import com.paystream.common.id.IdPrefix;
import com.paystream.common.id.PublicIds;
import com.paystream.events.EventEnvelope;
import com.paystream.events.EventPayload;
import com.paystream.events.authorization.AcquirerOperation;
import com.paystream.events.authorization.AcquirerRequestIds;
import com.paystream.events.authorization.InquireStatusV1;
import com.paystream.events.authorization.OperationFailedV1;
import com.paystream.events.authorization.OperationFailureCode;
import com.paystream.events.authorization.OperationOutcomeUnknownV1;
import com.paystream.events.authorization.RefundFailedReplyV1;
import com.paystream.events.authorization.RefundPaymentV1;
import com.paystream.events.authorization.RefundSucceededReplyV1;
import com.paystream.events.authorization.UnknownOutcomeReason;
import com.paystream.events.authorization.Via;
import com.paystream.events.reconciliation.OutcomeResolvedV1;
import com.paystream.events.reconciliation.ResolvedOutcome;
import com.paystream.payment.domain.Actor;
import com.paystream.payment.domain.CaptureMethod;
import com.paystream.payment.domain.Currency;
import com.paystream.payment.domain.Money;
import com.paystream.payment.domain.Payment;
import com.paystream.payment.domain.Refund;
import com.paystream.payment.domain.RefundStatus;
import com.paystream.payment.domain.RefundStep;
import com.paystream.payment.domain.ResolvedVia;
import com.paystream.payment.refund.RefundProcess.Command;
import com.paystream.payment.refund.RefundProcess.Decision;
import com.paystream.payment.refund.RefundProcess.Failed;
import com.paystream.payment.refund.RefundProcess.Succeeded;
import com.paystream.payment.refund.RefundProcess.Verdict;
import com.paystream.payment.saga.NextAction;
import com.paystream.payment.saga.SagaProperties;
import com.paystream.payment.saga.SagaViolationException;
import com.paystream.payment.support.SagaFixtures;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** Design §8 "Unit: RefundProcess table": every (step, reply, current/stale) case that matters. */
class RefundProcessTest {

    private static final Instant T0 = Instant.parse("2026-12-20T10:00:00Z");
    private static final Duration OVERDUE = Duration.ofSeconds(30);
    private static final List<Duration> NEVER_SENT =
            List.of(Duration.ofSeconds(1), Duration.ofSeconds(2), Duration.ofSeconds(5));
    private static final List<Duration> INQUIRY =
            List.of(Duration.ofSeconds(2), Duration.ofSeconds(10), Duration.ofSeconds(60));

    private final RefundProcess process =
            new RefundProcess(
                    new SagaProperties(
                            OVERDUE,
                            INQUIRY,
                            List.of(Duration.ofSeconds(2)),
                            Duration.ofDays(7),
                            NEVER_SENT,
                            Duration.ofHours(1),
                            new SagaProperties.InquiryNotSent(Duration.ofSeconds(5), 2),
                            new SagaProperties.Scheduler(true, Duration.ofSeconds(1), 100),
                            new SagaProperties.Consumer(
                                    true, 1, Duration.ofMillis(200), Duration.ofSeconds(5))));

    private final Payment p = captured();
    private final Refund r = p.reserveRefund(40_000L, null, null, T0);
    private final String pay = p.publicId();
    private final String key = AcquirerRequestIds.of(pay, AcquirerOperation.REFUND, 1);
    private final String captureKey = AcquirerRequestIds.of(pay, AcquirerOperation.CAPTURE, 1);
    private Command last;

    private Command start() {
        last = process.start(p, r, captureKey, T0);
        return last;
    }

    private Decision reply(EventPayload data, Instant now) {
        return reply(last.eventId(), data, now);
    }

    private Decision reply(String causation, EventPayload data, Instant now) {
        EventEnvelope envelope =
                EventEnvelope.builder(data)
                        .aggregateVersion(1)
                        .merchantId(PublicIds.encode(IdPrefix.MERCHANT, p.getMerchantId()))
                        .livemode(false)
                        .occurredAt(now)
                        .producer("authorization-service")
                        .causationId(causation)
                        .build();
        return process.onReply(pay, r, envelope, now);
    }

    private RefundSucceededReplyV1 succeeded(Via via) {
        return new RefundSucceededReplyV1(pay, key, 40_000, "INR", "acq_r1", via);
    }

    private OperationOutcomeUnknownV1 notSent() {
        return new OperationOutcomeUnknownV1(
                pay, AcquirerOperation.REFUND, key, UnknownOutcomeReason.ACQUIRER_UNREACHABLE);
    }

    private OperationOutcomeUnknownV1 unknown() {
        return new OperationOutcomeUnknownV1(
                pay, AcquirerOperation.REFUND, key, UnknownOutcomeReason.TIMEOUT);
    }

    private OutcomeResolvedV1 resolved(ResolvedOutcome outcome, Long amount, String decline) {
        boolean ok = outcome == ResolvedOutcome.SUCCEEDED;
        return new OutcomeResolvedV1(
                pay,
                AcquirerOperation.REFUND,
                key,
                outcome,
                "2026-12-20",
                amount,
                ok ? "INR" : null,
                ok ? "acq_r1" : null,
                null,
                null,
                decline,
                T0.plusSeconds(3600));
    }

    @Test
    void startSendsTheRefundAndAwaitsItsReply() {
        Command c = start();

        var data = (RefundPaymentV1) c.data();
        assertThat(data.acquirerRequestId()).isEqualTo(pay + ":refund:1");
        assertThat(data.captureRequestId()).isEqualTo(pay + ":capture:1");
        assertThat(data.amount()).isEqualTo(40_000);
        assertThat(r.step()).isEqualTo(RefundStep.REFUND);
        assertThat(r.nextAction()).isEqualTo(NextAction.AWAIT);
        assertThat(r.nextActionAt()).isEqualTo(T0.plus(OVERDUE));
        assertThat(r.currentCommandId()).isEqualTo(PublicIds.decode(IdPrefix.EVENT, c.eventId()));
    }

    @Test
    void successAndBankDeclineAreOutcomes() {
        start();
        assertThat(reply(succeeded(Via.REQUEST), T0))
                .isEqualTo(
                        new Decision(
                                Verdict.APPLIED, new Succeeded("acq_r1", ResolvedVia.REQUEST)));
        assertThat(reply(new RefundFailedReplyV1(pay, key, "refund_not_allowed", Via.REQUEST), T0))
                .isEqualTo(
                        new Decision(
                                Verdict.APPLIED,
                                new Failed("refund_not_allowed", ResolvedVia.REQUEST)));
    }

    @Test
    void aTechnicalFailureIsAFailureInPaystreamWords() {
        start();
        Decision d =
                reply(
                        new OperationFailedV1(
                                pay,
                                AcquirerOperation.REFUND,
                                key,
                                OperationFailureCode.NOT_PROCESSED),
                        T0);
        assertThat(d.outcome())
                .isEqualTo(new Failed("acquirer_not_processed", ResolvedVia.REQUEST));
    }

    /** Phase 14 F12: as for payments, a never-sent inquiry spends no budget, up to a limit. */
    @Test
    void aNeverSentInquirySpendsNoBudgetUpToTheLimit() {
        start();
        reply(unknown(), T0);
        Instant now = r.nextActionAt();
        last = process.onDue(p, r, captureKey, now);
        reply(notSent(), now);
        assertThat(r.inquiryNotSent()).isEqualTo(1);
        assertThat(r.nextActionAt()).isBetween(now.plusMillis(2_500), now.plusMillis(7_500));

        now = r.nextActionAt();
        last = process.onDue(p, r, captureKey, now);
        reply(unknown(), now);
        assertThat(r.nextActionAt()).isEqualTo(now.plus(INQUIRY.get(1))); // the budget is intact

        for (int i = 0; i < 2; i++) { // the second, then over the limit of 2
            now = r.nextActionAt();
            last = process.onDue(p, r, captureKey, now);
            reply(notSent(), now);
        }
        assertThat(r.inquiryNotSent()).isEqualTo(2);
        assertThat(r.nextActionAt()).isEqualTo(now.plus(INQUIRY.get(2))); // counted as a try
    }

    @Test
    void unknownInquiresWithBackoffThenStuckNeverResends() {
        start();
        String refundCommand = last.eventId();
        assertThat(reply(unknown(), T0)).isEqualTo(Decision.CONTINUES);
        assertThat(r.step()).isEqualTo(RefundStep.INQUIRE);
        assertThat(r.nextAction()).isEqualTo(NextAction.SEND);
        assertThat(r.nextActionAt()).isEqualTo(T0.plusSeconds(2));

        Instant now = T0;
        for (int i = 1; i <= INQUIRY.size(); i++) {
            now = r.nextActionAt();
            last = process.onDue(p, r, captureKey, now);
            var inquiry = (InquireStatusV1) last.data();
            assertThat(inquiry.operation()).isEqualTo(AcquirerOperation.REFUND);
            assertThat(inquiry.acquirerRequestId()).isEqualTo(key); // never renumbered (P9-4)
            assertThat(r.stepAttempt()).isEqualTo(i);
            assertThat(r.nextAction()).isEqualTo(NextAction.AWAIT);
            reply(unknown(), now);
            if (i < INQUIRY.size()) {
                assertThat(r.nextActionAt()).isEqualTo(now.plus(INQUIRY.get(i)));
            }
        }
        assertThat(r.step()).isEqualTo(RefundStep.STUCK);
        assertThat(r.stuckReason()).isEqualTo(RefundProcess.INQUIRY_BUDGET_SPENT);
        assertThat(r.nextAction()).isNull();
        assertThat(r.getStatus()).isEqualTo(RefundStatus.PENDING);
        assertThat(refundCommand).isNotEqualTo(last.eventId());
        // a STUCK refund still accepts a definitive answer to its last command
        assertThat(reply(succeeded(Via.INQUIRY), now).outcome())
                .isEqualTo(new Succeeded("acq_r1", ResolvedVia.INQUIRY));
    }

    @Test
    void aLateDefinitiveAnswerToTheRefundCommandIsAcceptedWhileInquiring() {
        start();
        reply(unknown(), T0); // step INQUIRE, nothing sent yet: the refund command is current
        assertThat(reply(succeeded(Via.REQUEST), T0.plusSeconds(1)).verdict())
                .isEqualTo(Verdict.APPLIED);
    }

    @Test
    void aReplyToAnOlderCommandIsStale() {
        start();
        String refundCommand = last.eventId();
        reply(unknown(), T0);
        last = process.onDue(p, r, captureKey, T0.plusSeconds(2));

        assertThat(reply(refundCommand, succeeded(Via.REQUEST), T0.plusSeconds(3)))
                .isEqualTo(Decision.STALE);
        assertThat(reply(null, succeeded(Via.REQUEST), T0.plusSeconds(3)))
                .isEqualTo(Decision.STALE);
    }

    @Test
    void aSuccessForAFailedRefundIsADiscrepancyAnythingElseAfterTheEndIsStale() {
        start();
        p.refundFailed(r, "acquirer_not_processed", T0);

        assertThat(reply(succeeded(Via.INQUIRY), T0)).isEqualTo(Decision.LATE);
        assertThat(reply(unknown(), T0)).isEqualTo(Decision.STALE);
    }

    @Test
    void aReplyForAnotherRefundOrAnotherAmountIsABug() {
        start();
        String other = AcquirerRequestIds.of(pay, AcquirerOperation.REFUND, 2);
        assertThatThrownBy(() ->
                        reply(
                                new RefundSucceededReplyV1(
                                        pay, other, 40_000, "INR", "a", Via.REQUEST),
                                T0))
                .isInstanceOf(SagaViolationException.class);
        assertThatThrownBy(() ->
                        reply(
                                new RefundSucceededReplyV1(
                                        pay, key, 39_999, "INR", "a", Via.REQUEST),
                                T0))
                .isInstanceOf(SagaViolationException.class)
                .hasMessageContaining("answered with 39999");
    }

    @Test
    void aRefundAwaitingItsReplyIsNeverSentOnATimer() {
        start();
        assertThatThrownBy(() -> process.onDue(p, r, captureKey, T0.plus(OVERDUE)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("nothing to send");
    }

    @Test
    void theAcquirersFileEndsAPendingRefundResolvedViaReconciliation() {
        start();
        assertThat(
                        process.onResolution(
                                pay, r, resolved(ResolvedOutcome.SUCCEEDED, 40_000L, null), T0))
                .isEqualTo(
                        new Decision(
                                Verdict.APPLIED,
                                new Succeeded("acq_r1", ResolvedVia.RECONCILIATION)));
        assertThat(
                        process.onResolution(
                                pay, r, resolved(ResolvedOutcome.DECLINED, null, "limit"), T0))
                .isEqualTo(
                        new Decision(
                                Verdict.APPLIED, new Failed("limit", ResolvedVia.RECONCILIATION)));
        assertThat(process.onResolution(pay, r, resolved(ResolvedOutcome.DECLINED, null, null), T0))
                .isEqualTo(
                        new Decision(
                                Verdict.APPLIED,
                                new Failed("refund_declined", ResolvedVia.RECONCILIATION)));
        assertThat(
                        process.onResolution(
                                pay, r, resolved(ResolvedOutcome.NOT_PROCESSED, null, null), T0))
                .isEqualTo(
                        new Decision(
                                Verdict.APPLIED,
                                new Failed("acquirer_not_processed", ResolvedVia.RECONCILIATION)));
    }

    @Test
    void aResolutionOfAnEndedRefundIsStaleUnlessTheBankRefundedWhatWeFailed() {
        start();
        p.refundFailed(r, "acquirer_not_processed", T0);

        assertThat(
                        process.onResolution(
                                pay, r, resolved(ResolvedOutcome.SUCCEEDED, 40_000L, null), T0))
                .isEqualTo(Decision.LATE);
        assertThat(
                        process.onResolution(
                                pay, r, resolved(ResolvedOutcome.NOT_PROCESSED, null, null), T0))
                .isEqualTo(Decision.STALE);
    }

    @Test
    void aResolutionForAnotherRefundOrAnotherAmountIsABug() {
        start();
        String other = AcquirerRequestIds.of(pay, AcquirerOperation.REFUND, 2);
        OutcomeResolvedV1 ok = resolved(ResolvedOutcome.SUCCEEDED, 40_000L, null);
        OutcomeResolvedV1 elsewhere =
                new OutcomeResolvedV1(
                        pay,
                        AcquirerOperation.REFUND,
                        other,
                        ok.outcome(),
                        ok.businessDate(),
                        ok.amount(),
                        ok.currency(),
                        ok.acquirerReference(),
                        null,
                        null,
                        null,
                        ok.resolvedAt());

        assertThatThrownBy(() -> process.onResolution(pay, r, elsewhere, T0))
                .isInstanceOf(SagaViolationException.class);
        assertThatThrownBy(() ->
                        process.onResolution(
                                pay, r, resolved(ResolvedOutcome.SUCCEEDED, 39_999L, null), T0))
                .isInstanceOf(SagaViolationException.class)
                .hasMessageContaining("resolved with 39999");
        assertThat(r.getStatus()).isEqualTo(RefundStatus.PENDING);
    }

    @Test
    void routing() {
        assertThat(RefundProcess.isRefundReply(succeeded(Via.REQUEST))).isTrue();
        assertThat(RefundProcess.isRefundReply(unknown())).isTrue();
        assertThat(
                        RefundProcess.isRefundReply(
                                new OperationOutcomeUnknownV1(
                                        pay,
                                        AcquirerOperation.CAPTURE,
                                        AcquirerRequestIds.of(pay, AcquirerOperation.CAPTURE, 1),
                                        UnknownOutcomeReason.TIMEOUT)))
                .isFalse();
        assertThat(RefundProcess.isRefundReply(SagaFixtures.approved(pay, 1, Via.REQUEST)))
                .isFalse();
        assertThat(RefundProcess.sequenceOf(pay + ":refund:12")).isEqualTo(12);
    }

    // --- Phase 11 (P11-4): a refund the bank never received
    // ---------------------------------------

    private OperationFailedV1 unreachable(String requestId) {
        return new OperationFailedV1(
                pay,
                AcquirerOperation.REFUND,
                requestId,
                OperationFailureCode.ACQUIRER_UNREACHABLE);
    }

    private String tryKey(int number) {
        return AcquirerRequestIds.of(pay, AcquirerOperation.REFUND, number);
    }

    @Test
    void neverReceivedIsSentAgainWithANewRequestIdAfterAPause() {
        start();

        assertThat(reply(unreachable(key), T0)).isEqualTo(Decision.CONTINUES);
        assertThat(r.getStatus()).isEqualTo(RefundStatus.PENDING);
        assertThat(r.step()).isEqualTo(RefundStep.REFUND);
        assertThat(r.nextAction()).isEqualTo(NextAction.SEND);
        assertThat(r.nextActionAt()).isEqualTo(T0.plus(NEVER_SENT.getFirst()));
        assertThat(r.currentCommandId()).isNull();
        assertThat(r.requestTry()).isEqualTo(2);

        last = process.onDue(p, r, captureKey, r.nextActionAt());

        var data = (RefundPaymentV1) last.data();
        assertThat(data.acquirerRequestId()).isEqualTo(pay + ":refund:1001");
        assertThat(data.captureRequestId()).isEqualTo(captureKey);
        assertThat(data.amount()).isEqualTo(40_000);
        assertThat(r.nextAction()).isEqualTo(NextAction.AWAIT);
    }

    @Test
    void followsTheBackoffAndSucceedsWhenTheBankIsBack() {
        start();
        Instant now = T0;
        for (int attempt = 1; attempt <= 4; attempt++) {
            reply(unreachable(tryKey((attempt - 1) * 1000 + 1)), now);
            Duration expected = NEVER_SENT.get(Math.min(attempt - 1, NEVER_SENT.size() - 1));
            assertThat(r.nextActionAt()).isEqualTo(now.plus(expected));
            now = r.nextActionAt();
            last = process.onDue(p, r, captureKey, now);
        }

        Decision d =
                reply(
                        new RefundSucceededReplyV1(
                                pay, tryKey(4001), 40_000, "INR", "acq_r1", Via.REQUEST),
                        now);

        assertThat(d.outcome()).isEqualTo(new Succeeded("acq_r1", ResolvedVia.REQUEST));
    }

    @Test
    void anEarlierTrysReplyIsStaleUnlessItSaysMoneyMoved() {
        start();
        String firstCommand = last.eventId();
        reply(unreachable(key), T0);
        last = process.onDue(p, r, captureKey, r.nextActionAt());

        assertThat(reply(firstCommand, unreachable(key), T0)).isEqualTo(Decision.STALE);
        assertThat(reply(firstCommand, succeeded(Via.REQUEST), T0)).isEqualTo(Decision.LATE);
        assertThat(
                        process.onResolution(
                                pay, r, resolved(ResolvedOutcome.NOT_PROCESSED, null, null), T0))
                .isEqualTo(Decision.STALE);
        assertThat(
                        process.onResolution(
                                pay, r, resolved(ResolvedOutcome.SUCCEEDED, 40_000L, null), T0))
                .isEqualTo(Decision.LATE);
        assertThat(r.getStatus()).isEqualTo(RefundStatus.PENDING); // the current try decides
    }

    @Test
    void afterRefundRetryForItFailsAsBefore() {
        start();
        Instant late = T0.plus(Duration.ofHours(1)).minusMillis(500);

        Decision d = reply(unreachable(key), late);

        assertThat(d.outcome()).isEqualTo(new Failed("acquirer_unreachable", ResolvedVia.REQUEST));
    }

    @Test
    void notProcessedFromAnInquiryIsNotSentAgain() {
        start();
        reply(unknown(), T0);
        last = process.onDue(p, r, captureKey, r.nextActionAt());

        Decision d =
                reply(
                        new OperationFailedV1(
                                pay,
                                AcquirerOperation.REFUND,
                                key,
                                OperationFailureCode.NOT_PROCESSED),
                        T0);

        assertThat(d.outcome())
                .isEqualTo(new Failed("acquirer_not_processed", ResolvedVia.INQUIRY));
    }

    @Test
    void everyTrysRequestIdLeadsBackToItsRefund() {
        assertThat(RefundProcess.sequenceOf(pay + ":refund:12")).isEqualTo(12);
        assertThat(RefundProcess.sequenceOf(pay + ":refund:1012")).isEqualTo(12);
        assertThat(RefundProcess.sequenceOf(pay + ":refund:999999")).isEqualTo(999);
    }

    @Test
    void aPaymentHasAtMost999Refunds() {
        Payment many = captured();
        for (int i = 0; i < Refund.MAX_PER_PAYMENT; i++) {
            many.reserveRefund(1L, null, null, T0);
        }

        assertThatThrownBy(() -> many.reserveRefund(1L, null, null, T0))
                .isInstanceOf(PaystreamException.class)
                .hasMessageContaining("at most 999 refunds");
    }

    private static Payment captured() {
        Payment p =
                Payment.create(
                        UUID.randomUUID(),
                        false,
                        new Payment.Details(
                                Money.of(125_000, Currency.INR),
                                CaptureMethod.AUTOMATIC,
                                "card",
                                "tok_visa",
                                null,
                                null,
                                null,
                                null),
                        Actor.apiKey(UUID.randomUUID()),
                        T0,
                        Duration.ofMinutes(30));
        p.confirm(Actor.apiKey(UUID.randomUUID()), T0);
        p.authorized(
                new Payment.Authorization(125_000, Currency.INR, "A1B2C3", "acq_1", "VISA", "4242"),
                T0,
                Duration.ofDays(7),
                UUID.randomUUID());
        p.capturePending(125_000, T0, UUID.randomUUID());
        p.captured(125_000, Currency.INR, T0, UUID.randomUUID());
        return p;
    }
}
