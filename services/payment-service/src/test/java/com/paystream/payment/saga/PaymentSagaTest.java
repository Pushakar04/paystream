package com.paystream.payment.saga;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.paystream.common.id.IdPrefix;
import com.paystream.common.id.PublicIds;
import com.paystream.events.EventEnvelope;
import com.paystream.events.EventPayload;
import com.paystream.events.authorization.AcquirerOperation;
import com.paystream.events.authorization.AcquirerRequestIds;
import com.paystream.events.authorization.AuthorizationApprovedV1;
import com.paystream.events.authorization.AuthorizationDeclinedV1;
import com.paystream.events.authorization.CaptureFailedV1;
import com.paystream.events.authorization.CaptureSucceededV1;
import com.paystream.events.authorization.Card;
import com.paystream.events.authorization.OperationFailedV1;
import com.paystream.events.authorization.OperationFailureCode;
import com.paystream.events.authorization.OperationOutcomeUnknownV1;
import com.paystream.events.authorization.UnknownOutcomeReason;
import com.paystream.events.authorization.Via;
import com.paystream.events.authorization.VoidSucceededV1;
import com.paystream.events.payment.CardBrand;
import com.paystream.payment.domain.Actor;
import com.paystream.payment.domain.CancellationReason;
import com.paystream.payment.domain.CaptureMethod;
import com.paystream.payment.domain.Currency;
import com.paystream.payment.domain.Money;
import com.paystream.payment.domain.Payment;
import com.paystream.payment.domain.PaymentStatus;
import com.paystream.payment.saga.PaymentChange.Authorized;
import com.paystream.payment.saga.PaymentChange.CancelledAfterCaptureFailure;
import com.paystream.payment.saga.PaymentChange.CaptureFailed;
import com.paystream.payment.saga.PaymentChange.CapturePending;
import com.paystream.payment.saga.PaymentChange.CaptureUnknown;
import com.paystream.payment.saga.PaymentChange.Captured;
import com.paystream.payment.saga.PaymentChange.Declined;
import com.paystream.payment.saga.PaymentChange.Failed;
import com.paystream.payment.saga.PaymentChange.OutcomeUnknown;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

/**
 * Design §2.2 and §2.8 as a table: (step, reply, current or stale) → payment transitions, saga
 * change, command. A pure function, so no Spring and no database: each test drives a real {@link
 * Payment} and {@link SagaInstance} through {@link PaymentSaga}, applying its changes the way
 * {@code SagaService} does.
 */
class PaymentSagaTest {

    private static final Instant T0 = Instant.parse("2026-12-15T10:00:00Z");
    private static final Duration OVERDUE = Duration.ofSeconds(30);
    private static final List<Duration> INQUIRY = durations(2, 10, 60);
    private static final List<Duration> NEVER_SENT = durations(1, 2, 5);
    private static final SagaProperties.InquiryNotSent NOT_SENT =
            new SagaProperties.InquiryNotSent(Duration.ofSeconds(5), 3);
    private static final List<Duration> VOID = durations(2, 10);
    private static final Duration VALIDITY = Duration.ofDays(7);

    private final PaymentSaga saga =
            new PaymentSaga(
                    new SagaProperties(
                            OVERDUE,
                            INQUIRY,
                            VOID,
                            VALIDITY,
                            NEVER_SENT,
                            Duration.ofHours(1),
                            NOT_SENT,
                            new SagaProperties.Scheduler(true, Duration.ofSeconds(1), 100),
                            new SagaProperties.Consumer(
                                    true, 1, Duration.ofMillis(200), Duration.ofSeconds(5))));

    /** One payment's saga in progress. */
    private final class Run {
        final Payment p;
        final SagaInstance s;
        SagaCommand last;
        Instant now = T0;

        Run(CaptureMethod method) {
            p = payment(method);
            p.confirm(Actor.apiKey(UUID.randomUUID()), T0);
            PaymentSaga.Start started = saga.start(p, T0);
            s = started.saga();
            last = started.command();
        }

        /** A reply to the last command sent, one second later. */
        Decision reply(EventPayload data) {
            return replyTo(last.eventId(), data);
        }

        Decision replyTo(String causationId, EventPayload data) {
            now = now.plusSeconds(1);
            Decision d = saga.onReply(p, s, envelope(data, causationId), now);
            apply(d);
            return d;
        }

        /** The saga's alarm goes off. */
        Decision due() {
            now = s.nextActionAt();
            Decision d = saga.onDue(p, s, now);
            apply(d);
            return d;
        }

        private void apply(Decision d) {
            d.changes().forEach(c -> PaymentChange.applyTo(p, c, now, VALIDITY, UUID.randomUUID()));
            if (d.command() != null) {
                last = d.command();
            }
        }

        String key(AcquirerOperation op) {
            return AcquirerRequestIds.of(p.publicId(), op, 1);
        }

        AuthorizationApprovedV1 approved() {
            return new AuthorizationApprovedV1(
                    p.publicId(),
                    key(AcquirerOperation.AUTHORIZE),
                    125_000,
                    "INR",
                    "A1B2C3",
                    "acq_ref_1",
                    new Card(CardBrand.VISA, "4242"),
                    Via.REQUEST);
        }

        OperationOutcomeUnknownV1 unknown(AcquirerOperation op) {
            return new OperationOutcomeUnknownV1(
                    p.publicId(), op, key(op), UnknownOutcomeReason.TIMEOUT);
        }

        /** An inquiry that authorization-service never sent (breaker open, bulkhead full). */
        OperationOutcomeUnknownV1 notSent(AcquirerOperation op) {
            return new OperationOutcomeUnknownV1(
                    p.publicId(), op, key(op), UnknownOutcomeReason.ACQUIRER_UNREACHABLE);
        }

        OperationFailedV1 failed(AcquirerOperation op, OperationFailureCode code) {
            return new OperationFailedV1(p.publicId(), op, key(op), code);
        }

        CaptureSucceededV1 captured() {
            return new CaptureSucceededV1(
                    p.publicId(),
                    key(AcquirerOperation.CAPTURE),
                    125_000,
                    "INR",
                    "acq_ref_2",
                    Via.REQUEST);
        }

        /** Reconciliation's answer, synthesized as a reply (Phase 9d), one second later. */
        Decision resolve(EventPayload answer) {
            now = now.plusSeconds(1);
            Decision d = saga.onResolution(p, s, answer, now);
            apply(d);
            return d;
        }

        /** The authorize unanswered through every inquiry: STUCK. */
        Run stuckInAuthorize() {
            reply(unknown(AcquirerOperation.AUTHORIZE));
            for (int i = 0; i < INQUIRY.size(); i++) {
                due();
                reply(unknown(AcquirerOperation.AUTHORIZE));
            }
            assertThat(s.status()).isEqualTo(SagaStatus.STUCK);
            return this;
        }

        AuthorizationApprovedV1 approvedFromFile() {
            AuthorizationApprovedV1 a = approved();
            return new AuthorizationApprovedV1(
                    a.paymentId(),
                    a.acquirerRequestId(),
                    a.amountAuthorized(),
                    a.currency(),
                    a.authorizationCode(),
                    a.acquirerReference(),
                    a.card(),
                    Via.INQUIRY);
        }

        /** Authorized and capture requested (AUTOMATIC). */
        Run inCapture() {
            reply(approved());
            return this;
        }
    }

    @Test
    void confirmSendsAuthorizeAndAwaitsItsReply() {
        Run r = new Run(CaptureMethod.AUTOMATIC);

        assertThat(r.last).isInstanceOf(SagaCommand.Authorize.class);
        assertThat(r.last.acquirerRequestId()).isEqualTo(r.key(AcquirerOperation.AUTHORIZE));
        assertThat(r.s.step()).isEqualTo(SagaStep.AUTHORIZE);
        assertThat(r.s.currentCommandId()).isEqualTo(PaymentSaga.uuid(r.last.eventId()));
        assertThat(r.s.nextAction()).isEqualTo(NextAction.AWAIT);
        assertThat(r.s.nextActionAt()).isEqualTo(T0.plus(OVERDUE));
    }

    @Nested
    class Authorize {

        @Test
        void approvedAutomaticCapturesInTheSameDecision() {
            Run r = new Run(CaptureMethod.AUTOMATIC);

            Decision d = r.reply(r.approved());

            assertThat(d.changes())
                    .extracting(Object::getClass)
                    .containsExactly(Authorized.class, CapturePending.class);
            assertThat(d.changes().get(1)).isEqualTo(new CapturePending(125_000));
            var capture = (SagaCommand.Capture) d.command();
            assertThat(capture.acquirerRequestId()).isEqualTo(r.key(AcquirerOperation.CAPTURE));
            assertThat(capture.authorizationRequestId())
                    .isEqualTo(r.key(AcquirerOperation.AUTHORIZE));
            assertThat(capture.amount()).isEqualTo(125_000);
            assertThat(r.s.step()).isEqualTo(SagaStep.CAPTURE);
            assertThat(r.s.currentCommandId()).isEqualTo(PaymentSaga.uuid(capture.eventId()));
            assertThat(r.p.getStatus()).isEqualTo(PaymentStatus.CAPTURE_PENDING);
            assertThat(r.p.getAuthorizationCode()).isEqualTo("A1B2C3");
            assertThat(r.p.getCardBrand()).isEqualTo("visa");
            // P7-11: expires_at is now the authorization's validity
            assertThat(r.p.getExpiresAt()).isEqualTo(r.now.plus(VALIDITY));
        }

        @Test
        void approvedManualWaitsForTheMerchant() {
            Run r = new Run(CaptureMethod.MANUAL);

            Decision d = r.reply(r.approved());

            assertThat(d.changes()).extracting(Object::getClass).containsExactly(Authorized.class);
            assertThat(d.command()).isNull();
            assertThat(r.s.step()).isEqualTo(SagaStep.WAITING);
            assertThat(r.s.status()).isEqualTo(SagaStatus.WAITING);
            assertThat(r.s.currentCommandId()).isNull();
            assertThat(r.s.nextActionAt()).isNull();
            assertThat(r.p.getStatus()).isEqualTo(PaymentStatus.AUTHORIZED);
        }

        @Test
        void declinedCompletes() {
            Run r = new Run(CaptureMethod.AUTOMATIC);

            Decision d =
                    r.reply(
                            new AuthorizationDeclinedV1(
                                    r.p.publicId(),
                                    r.key(AcquirerOperation.AUTHORIZE),
                                    "insufficient_funds",
                                    Via.REQUEST));

            assertThat(d.changes()).containsExactly(new Declined("insufficient_funds"));
            assertThat(r.s.status()).isEqualTo(SagaStatus.COMPLETED);
            assertThat(r.p.getStatus()).isEqualTo(PaymentStatus.DECLINED);
            assertThat(r.p.getFailureCode()).isEqualTo("insufficient_funds");
        }

        @Test
        void neverSentIsFailed() {
            Run r = new Run(CaptureMethod.AUTOMATIC);

            Decision d =
                    r.reply(
                            r.failed(
                                    AcquirerOperation.AUTHORIZE,
                                    OperationFailureCode.ACQUIRER_UNREACHABLE));

            assertThat(d.changes()).containsExactly(new Failed("acquirer_unreachable"));
            assertThat(r.p.getStatus()).isEqualTo(PaymentStatus.FAILED);
            assertThat(r.s.status()).isEqualTo(SagaStatus.COMPLETED);
        }

        /** §1.1: never resend, never conclude: ask, after a pause. */
        @Test
        void unknownSchedulesAnInquiryAndSendsNothingNow() {
            Run r = new Run(CaptureMethod.AUTOMATIC);
            UUID original = r.s.currentCommandId();

            Decision d = r.reply(r.unknown(AcquirerOperation.AUTHORIZE));

            assertThat(d.changes()).containsExactly(new OutcomeUnknown());
            assertThat(d.command()).isNull();
            assertThat(r.p.getStatus()).isEqualTo(PaymentStatus.OUTCOME_UNKNOWN);
            assertThat(r.s.step()).isEqualTo(SagaStep.INQUIRE);
            assertThat(r.s.inquiryOperation()).isEqualTo(AcquirerOperation.AUTHORIZE);
            assertThat(r.s.nextAction()).isEqualTo(NextAction.SEND);
            assertThat(r.s.nextActionAt()).isEqualTo(r.now.plus(INQUIRY.get(0)));
            assertThat(r.s.currentCommandId()).isEqualTo(original); // see the race tests
        }
    }

    @Nested
    class Inquire {

        @Test
        void theAlarmSendsAnInquiryForTheSameOperationWithANewCommandId() {
            Run r = new Run(CaptureMethod.AUTOMATIC);
            r.reply(r.unknown(AcquirerOperation.AUTHORIZE));
            UUID original = r.s.currentCommandId();

            Decision d = r.due();

            var inquire = (SagaCommand.Inquire) d.command();
            assertThat(inquire.operation()).isEqualTo(AcquirerOperation.AUTHORIZE);
            assertThat(inquire.acquirerRequestId()).isEqualTo(r.key(AcquirerOperation.AUTHORIZE));
            assertThat(r.s.currentCommandId())
                    .isNotEqualTo(original)
                    .isEqualTo(PaymentSaga.uuid(inquire.eventId()));
            assertThat(r.s.stepAttempt()).isEqualTo(1);
            assertThat(r.s.nextAction()).isEqualTo(NextAction.AWAIT);
            assertThat(d.changes()).isEmpty();
        }

        @Test
        void anApprovalFoundByInquiryContinuesToCapture() {
            Run r = new Run(CaptureMethod.AUTOMATIC);
            r.reply(r.unknown(AcquirerOperation.AUTHORIZE));
            r.due();

            Decision d = r.reply(r.approved());

            assertThat(d.changes())
                    .extracting(Object::getClass)
                    .containsExactly(Authorized.class, CapturePending.class);
            assertThat(r.p.getStatus()).isEqualTo(PaymentStatus.CAPTURE_PENDING);
            assertThat(r.s.step()).isEqualTo(SagaStep.CAPTURE);
            assertThat(r.s.inquiryOperation()).isNull();
        }

        /** §6.2: NOT_FOUND after not-found-after means the bank never processed it. */
        @Test
        void notProcessedIsDeclined() {
            Run r = new Run(CaptureMethod.AUTOMATIC);
            r.reply(r.unknown(AcquirerOperation.AUTHORIZE));
            r.due();

            Decision d =
                    r.reply(
                            r.failed(
                                    AcquirerOperation.AUTHORIZE,
                                    OperationFailureCode.NOT_PROCESSED));

            assertThat(d.changes()).containsExactly(new Declined("acquirer_not_processed"));
            assertThat(r.p.getStatus()).isEqualTo(PaymentStatus.DECLINED);
        }

        @Test
        void stillUnknownBacksOffThenGetsStuck() {
            Run r = new Run(CaptureMethod.AUTOMATIC);
            r.reply(r.unknown(AcquirerOperation.AUTHORIZE));

            for (int i = 1; i < INQUIRY.size(); i++) {
                r.due();
                r.reply(r.unknown(AcquirerOperation.AUTHORIZE));
                assertThat(r.s.nextAction()).isEqualTo(NextAction.SEND);
                assertThat(r.s.nextActionAt()).isEqualTo(r.now.plus(INQUIRY.get(i)));
            }
            r.due(); // the last inquiry
            r.reply(r.unknown(AcquirerOperation.AUTHORIZE));

            assertThat(r.s.status()).isEqualTo(SagaStatus.STUCK);
            assertThat(r.s.stuckReason()).isEqualTo(PaymentSaga.INQUIRY_BUDGET_SPENT);
            assertThat(r.s.nextActionAt()).isNull();
            assertThat(r.s.stepAttempt()).isEqualTo(INQUIRY.size());
            assertThat(r.p.getStatus()).isEqualTo(PaymentStatus.OUTCOME_UNKNOWN);
        }

        /**
         * Phase 14 F12: an inquiry refused inside authorization-service (bulkhead full, breaker
         * open) never reached the bank. It is asked again soon, with jitter, and spends no step of
         * the backoff: "we didn't ask" is not "the bank couldn't say".
         */
        @Test
        void anInquiryThatWasNeverSentSpendsNoBudgetAndComesBackSoonWithJitter() {
            Run r = new Run(CaptureMethod.AUTOMATIC);
            r.reply(r.unknown(AcquirerOperation.AUTHORIZE));
            r.due(); // inquiry 1

            r.reply(r.notSent(AcquirerOperation.AUTHORIZE));

            assertThat(r.s.inquiryNotSent()).isEqualTo(1);
            assertThat(r.s.nextAction()).isEqualTo(NextAction.SEND);
            assertThat(r.s.nextActionAt())
                    .isBetween(r.now.plusMillis(2_500), r.now.plusMillis(7_500));
            r.due(); // inquiry 1, asked again
            r.reply(r.unknown(AcquirerOperation.AUTHORIZE));
            assertThat(r.s.nextActionAt()).isEqualTo(r.now.plus(INQUIRY.get(1))); // not get(2)
            for (int i = 2; i < INQUIRY.size(); i++) {
                r.due();
                r.reply(r.unknown(AcquirerOperation.AUTHORIZE));
                assertThat(r.s.nextActionAt()).isEqualTo(r.now.plus(INQUIRY.get(i)));
            }
            r.due();
            r.reply(r.unknown(AcquirerOperation.AUTHORIZE));
            assertThat(r.s.status()).isEqualTo(SagaStatus.STUCK); // after every real inquiry
            assertThat(r.s.stepAttempt()).isEqualTo(INQUIRY.size() + 1);
        }

        @Test
        void neverSentInquiriesAreBoundedSoAnUnreachableStatusApiStillGetsStuck() {
            Run r = new Run(CaptureMethod.AUTOMATIC);
            r.reply(r.unknown(AcquirerOperation.AUTHORIZE));
            for (int i = 0; i < NOT_SENT.limit(); i++) {
                r.due();
                r.reply(r.notSent(AcquirerOperation.AUTHORIZE));
            }
            assertThat(r.s.inquiryNotSent()).isEqualTo(NOT_SENT.limit());

            r.due();
            r.reply(r.notSent(AcquirerOperation.AUTHORIZE)); // over the limit: counts as a try
            assertThat(r.s.inquiryNotSent()).isEqualTo(NOT_SENT.limit());
            assertThat(r.s.nextActionAt()).isEqualTo(r.now.plus(INQUIRY.get(1)));
            for (int i = 2; i <= INQUIRY.size(); i++) {
                r.due();
                r.reply(r.notSent(AcquirerOperation.AUTHORIZE));
            }
            assertThat(r.s.status()).isEqualTo(SagaStatus.STUCK);
            assertThat(r.s.stuckReason()).isEqualTo(PaymentSaga.INQUIRY_BUDGET_SPENT);
        }

        @Test
        void eachInquiryPhaseStartsWithAFreshNeverSentAllowance() {
            Run r = new Run(CaptureMethod.AUTOMATIC);
            r.reply(r.unknown(AcquirerOperation.AUTHORIZE));
            r.due();
            r.reply(r.notSent(AcquirerOperation.AUTHORIZE));
            r.due();
            r.reply(r.approved()); // the inquiry found the approval: capture next
            r.reply(r.unknown(AcquirerOperation.CAPTURE));

            assertThat(r.s.inquiryOperation()).isEqualTo(AcquirerOperation.CAPTURE);
            assertThat(r.s.inquiryNotSent()).isZero();
        }

        @Test
        void aStuckSagaStillAcceptsALateAnswerToItsLastInquiry() {
            Run r = new Run(CaptureMethod.AUTOMATIC);
            r.reply(r.unknown(AcquirerOperation.AUTHORIZE));
            for (int i = 0; i < INQUIRY.size(); i++) {
                r.due();
                r.reply(r.unknown(AcquirerOperation.AUTHORIZE));
            }

            r.reply(r.approved()); // the same inquiry, answered again after a rebalance

            assertThat(r.p.getStatus()).isEqualTo(PaymentStatus.CAPTURE_PENDING);
            assertThat(r.s.status()).isEqualTo(SagaStatus.RUNNING);
            assertThat(r.s.stuckReason()).isNull();
        }

        @Test
        void aRepeatedUnknownBeforeTheFirstInquiryOnlyResetsTheAlarm() {
            Run r = new Run(CaptureMethod.AUTOMATIC);
            r.reply(r.unknown(AcquirerOperation.AUTHORIZE));

            r.reply(r.unknown(AcquirerOperation.AUTHORIZE));

            assertThat(r.s.stepAttempt()).isZero();
            assertThat(r.s.nextActionAt()).isEqualTo(r.now.plus(INQUIRY.get(0)));
            assertThat(r.s.status()).isEqualTo(SagaStatus.RUNNING);
        }
    }

    /** §2.8 and 7b §13.2: one command can get two replies, in either order. */
    @Nested
    class TwoRepliesToOneCommand {

        @Test
        void unknownThenApprovedTheApprovalIsAccepted() {
            Run r = new Run(CaptureMethod.AUTOMATIC);
            String authorize = r.last.eventId();
            r.replyTo(authorize, r.unknown(AcquirerOperation.AUTHORIZE));

            Decision d = r.replyTo(authorize, r.approved());

            assertThat(d.verdict()).isEqualTo(Decision.Verdict.APPLIED);
            assertThat(r.p.getStatus()).isEqualTo(PaymentStatus.CAPTURE_PENDING);
        }

        @Test
        void approvedThenUnknownTheUnknownIsStale() {
            Run r = new Run(CaptureMethod.AUTOMATIC);
            String authorize = r.last.eventId();
            r.replyTo(authorize, r.approved());

            Decision d = r.replyTo(authorize, r.unknown(AcquirerOperation.AUTHORIZE));

            assertThat(d.verdict()).isEqualTo(Decision.Verdict.STALE);
            assertThat(d.changes()).isEmpty();
            assertThat(r.p.getStatus()).isEqualTo(PaymentStatus.CAPTURE_PENDING);
        }

        @Test
        void theOriginalsLateAnswerAfterAnInquiryWasSentIsStale() {
            Run r = new Run(CaptureMethod.AUTOMATIC);
            String authorize = r.last.eventId();
            r.replyTo(authorize, r.unknown(AcquirerOperation.AUTHORIZE));
            r.due(); // inquiry sent: now only its answer counts

            Decision d = r.replyTo(authorize, r.approved());

            assertThat(d.verdict()).isEqualTo(Decision.Verdict.STALE);
            assertThat(r.p.getStatus()).isEqualTo(PaymentStatus.OUTCOME_UNKNOWN);
        }
    }

    @Nested
    class Correlation {

        @Test
        void aReplyToAnotherCommandIsStale() {
            Run r = new Run(CaptureMethod.AUTOMATIC);

            Decision d = r.replyTo(PublicIds.newId(IdPrefix.EVENT), r.approved());

            assertThat(d.verdict()).isEqualTo(Decision.Verdict.STALE);
            assertThat(r.p.getStatus()).isEqualTo(PaymentStatus.AUTHORIZATION_PENDING);
            assertThat(r.s.step()).isEqualTo(SagaStep.AUTHORIZE);
        }

        @Test
        void aReplyWithoutCausationIsStale() {
            Run r = new Run(CaptureMethod.AUTOMATIC);

            Decision d = saga.onReply(r.p, r.s, envelope(r.approved(), null), T0);

            assertThat(d.verdict()).isEqualTo(Decision.Verdict.STALE);
        }

        @Test
        void anyReplyAfterTheSagaFinishedIsStale() {
            Run r = new Run(CaptureMethod.AUTOMATIC).inCapture();
            String capture = r.last.eventId();
            r.reply(r.captured());

            Decision d = r.replyTo(capture, r.captured()); // the same answer, another event

            assertThat(d.verdict()).isEqualTo(Decision.Verdict.STALE);
            assertThat(r.p.getStatus()).isEqualTo(PaymentStatus.CAPTURED);
        }

        @Test
        void aCurrentReplyAboutAnotherOperationIsABug() {
            Run r = new Run(CaptureMethod.AUTOMATIC);

            assertThatThrownBy(() -> r.reply(r.unknown(AcquirerOperation.CAPTURE)))
                    .isInstanceOf(SagaViolationException.class)
                    .hasMessageContaining(":capture:1");
        }
        // A reply type that doesn't fit the step can't get past the check above: every reply's
        // acquirer_request_id must name its own operation (AcquirerRequestIds.check, 7a).
    }

    @Nested
    class Capture {

        @Test
        void capturedCompletes() {
            Run r = new Run(CaptureMethod.AUTOMATIC).inCapture();

            Decision d = r.reply(r.captured());

            assertThat(d.changes()).containsExactly(new Captured(125_000, Currency.INR));
            assertThat(r.p.getStatus()).isEqualTo(PaymentStatus.CAPTURED);
            assertThat(r.p.amountCaptured().minorUnits()).isEqualTo(125_000);
            assertThat(r.s.status()).isEqualTo(SagaStatus.COMPLETED);
            assertThat(r.s.step()).isEqualTo(SagaStep.DONE);
        }

        @Test
        void unknownInquiresAboutTheCapture() {
            Run r = new Run(CaptureMethod.AUTOMATIC).inCapture();

            Decision d = r.reply(r.unknown(AcquirerOperation.CAPTURE));
            assertThat(d.changes()).containsExactly(new CaptureUnknown(125_000));
            assertThat(r.p.getStatus()).isEqualTo(PaymentStatus.CAPTURE_UNKNOWN);
            assertThat(r.s.inquiryOperation()).isEqualTo(AcquirerOperation.CAPTURE);

            var inquire = (SagaCommand.Inquire) r.due().command();
            assertThat(inquire.acquirerRequestId()).isEqualTo(r.key(AcquirerOperation.CAPTURE));
            r.reply(r.captured());

            assertThat(r.p.getStatus()).isEqualTo(PaymentStatus.CAPTURED);
        }

        /** P7-7: AUTOMATIC → back to AUTHORIZED, then CANCELLED, and the hold is voided. */
        @Test
        void aFailedAutomaticCaptureCancelsAndVoids() {
            Run r = new Run(CaptureMethod.AUTOMATIC).inCapture();

            Decision d =
                    r.reply(
                            new CaptureFailedV1(
                                    r.p.publicId(),
                                    r.key(AcquirerOperation.CAPTURE),
                                    "authorization_expired",
                                    Via.REQUEST));

            assertThat(d.changes())
                    .containsExactly(
                            new CaptureFailed(125_000, "authorization_expired"),
                            new CancelledAfterCaptureFailure());
            var voidCommand = (SagaCommand.Void) d.command();
            assertThat(voidCommand.acquirerRequestId()).isEqualTo(r.key(AcquirerOperation.VOID));
            assertThat(voidCommand.authorizationRequestId())
                    .isEqualTo(r.key(AcquirerOperation.AUTHORIZE));
            assertThat(r.p.getStatus()).isEqualTo(PaymentStatus.CANCELLED);
            assertThat(r.p.getCancellationReason()).isEqualTo(CancellationReason.CAPTURE_FAILED);
            assertThat(r.p.history())
                    .extracting(c -> c.toStatus())
                    .endsWith(PaymentStatus.AUTHORIZED, PaymentStatus.CANCELLED);
            assertThat(r.s.step()).isEqualTo(SagaStep.VOID);
        }

        @Test
        void aCaptureTheBankRefusedIsAFailedCaptureToo() {
            Run r = new Run(CaptureMethod.AUTOMATIC).inCapture();

            Decision d =
                    r.reply(
                            r.failed(
                                    AcquirerOperation.CAPTURE,
                                    OperationFailureCode.ACQUIRER_REJECTED_REQUEST));

            assertThat(d.changes().getFirst())
                    .isEqualTo(new CaptureFailed(125_000, "acquirer_rejected_request"));
            assertThat(r.p.getStatus()).isEqualTo(PaymentStatus.CANCELLED);
        }
    }

    /**
     * Phase 11 (P11-4): a capture the acquirer never received (connection refused, breaker open) is
     * tried again with a new request id while the authorization holds, instead of cancelling.
     */
    @Nested
    class NeverReceivedCapture {

        private OperationFailedV1 unreachable(Run r, int attempt) {
            return new OperationFailedV1(
                    r.p.publicId(),
                    AcquirerOperation.CAPTURE,
                    captureKey(r, attempt),
                    OperationFailureCode.ACQUIRER_UNREACHABLE);
        }

        private String captureKey(Run r, int attempt) {
            return AcquirerRequestIds.of(r.p.publicId(), AcquirerOperation.CAPTURE, attempt);
        }

        @Test
        void isTriedAgainAsCaptureTwoAndThePaymentStaysCapturePending() {
            Run r = new Run(CaptureMethod.AUTOMATIC).inCapture();

            Decision d = r.reply(unreachable(r, 1));

            assertThat(d.changes()).isEmpty();
            assertThat(d.command()).isNull(); // nothing now: the alarm sends it
            assertThat(r.p.getStatus()).isEqualTo(PaymentStatus.CAPTURE_PENDING);
            assertThat(r.s.status()).isEqualTo(SagaStatus.RUNNING);
            assertThat(r.s.step()).isEqualTo(SagaStep.CAPTURE);
            assertThat(r.s.nextAction()).isEqualTo(NextAction.SEND);
            assertThat(r.s.nextActionAt()).isEqualTo(r.now.plus(NEVER_SENT.getFirst()));

            var again = (SagaCommand.Capture) r.due().command();

            assertThat(again.acquirerRequestId()).isEqualTo(captureKey(r, 2));
            assertThat(again.authorizationRequestId())
                    .isEqualTo(r.key(AcquirerOperation.AUTHORIZE));
            assertThat(again.amount()).isEqualTo(125_000);
            assertThat(r.s.nextAction()).isEqualTo(NextAction.AWAIT);
        }

        @Test
        void followsTheBackoffAndCapturesWhenTheBankIsBack() {
            Run r = new Run(CaptureMethod.AUTOMATIC).inCapture();

            for (int attempt = 1; attempt <= 5; attempt++) {
                r.reply(unreachable(r, attempt));
                Duration expected = NEVER_SENT.get(Math.min(attempt - 1, NEVER_SENT.size() - 1));
                assertThat(r.s.nextActionAt()).isEqualTo(r.now.plus(expected));
                r.due();
            }
            r.reply(
                    new CaptureSucceededV1(
                            r.p.publicId(),
                            captureKey(r, 6),
                            125_000,
                            "INR",
                            "acq_ref_2",
                            Via.REQUEST));

            assertThat(r.p.getStatus()).isEqualTo(PaymentStatus.CAPTURED);
            assertThat(r.s.status()).isEqualTo(SagaStatus.COMPLETED);
            assertThat(r.s.captureAttempt())
                    .isEqualTo(6); // refunds name the capture that went through
        }

        @Test
        void aManualCaptureIsTriedAgainToo() {
            Run r = new Run(CaptureMethod.MANUAL);
            r.reply(r.approved());
            r.p.requestCapture(125_000, Actor.apiKey(UUID.randomUUID()), r.now);
            r.last = saga.capture(r.p, r.s, 125_000, r.now);

            r.reply(unreachable(r, 1));

            assertThat(r.p.getStatus()).isEqualTo(PaymentStatus.CAPTURE_PENDING);
            assertThat(((SagaCommand.Capture) r.due().command()).acquirerRequestId())
                    .isEqualTo(captureKey(r, 2));
        }

        @Test
        void aLateDuplicateOfTheFailedReplyIsStale() {
            Run r = new Run(CaptureMethod.AUTOMATIC).inCapture();
            String firstCommand = r.last.eventId();
            r.reply(unreachable(r, 1));

            Decision d = r.replyTo(firstCommand, unreachable(r, 1));

            assertThat(d.verdict()).isEqualTo(Decision.Verdict.STALE);
            assertThat(r.s.operationKey()).isEqualTo(captureKey(r, 2));
        }

        /** The hold is gone at the bank by then: the capture failed, as before Phase 11. */
        @Test
        void whenTheAuthorizationWouldExpireItIsCancelledAsBefore() {
            Run r = new Run(CaptureMethod.AUTOMATIC).inCapture();
            r.now = r.p.getAuthorizedAt().plus(VALIDITY).minusMillis(500);

            Decision d = r.reply(unreachable(r, 1));

            assertThat(d.changes().getFirst())
                    .isEqualTo(new CaptureFailed(125_000, "acquirer_unreachable"));
            assertThat(r.p.getStatus()).isEqualTo(PaymentStatus.CANCELLED);
            assertThat(d.command()).isInstanceOf(SagaCommand.Void.class);
        }

        /** An inquiry's "not processed" may still be processed later: not retried (P11-4). */
        @Test
        void notProcessedFromAnInquiryIsNotTriedAgain() {
            Run r = new Run(CaptureMethod.AUTOMATIC).inCapture();
            r.reply(r.unknown(AcquirerOperation.CAPTURE));
            r.due();

            r.reply(r.failed(AcquirerOperation.CAPTURE, OperationFailureCode.NOT_PROCESSED));

            assertThat(r.p.getStatus()).isEqualTo(PaymentStatus.CANCELLED);
        }
    }

    /** P7-6: a compensation must eventually succeed. */
    @Nested
    class Void {

        private Run inVoid() {
            Run r = new Run(CaptureMethod.AUTOMATIC).inCapture();
            r.reply(
                    r.failed(
                            AcquirerOperation.CAPTURE,
                            OperationFailureCode.ACQUIRER_REJECTED_REQUEST));
            return r;
        }

        @Test
        void voidedCompletes() {
            Run r = inVoid();

            r.reply(
                    new VoidSucceededV1(
                            r.p.publicId(), r.key(AcquirerOperation.VOID), Via.REQUEST));

            assertThat(r.s.status()).isEqualTo(SagaStatus.COMPLETED);
            assertThat(r.p.getStatus()).isEqualTo(PaymentStatus.CANCELLED); // unchanged
        }

        /** Unknown: it may have landed, so the same request id again (an inquiry at 7b). */
        @Test
        void anUnknownVoidRetriesTheSameRequestIdForever() {
            Run r = inVoid();
            String key = r.key(AcquirerOperation.VOID);

            for (int attempt = 1; attempt <= 10; attempt++) {
                r.reply(r.unknown(AcquirerOperation.VOID));
                Duration expected = VOID.get(Math.min(attempt - 1, VOID.size() - 1));
                assertThat(r.s.nextActionAt()).isEqualTo(r.now.plus(expected));
                var again = (SagaCommand.Void) r.due().command();
                assertThat(again.acquirerRequestId()).isEqualTo(key);
            }

            assertThat(r.s.status()).isEqualTo(SagaStatus.RUNNING);
            assertThat(r.s.stepAttempt()).isEqualTo(11);
        }

        /**
         * Never sent / never processed: the same request id would only get the same FAILED re-reply
         * forever (one POST per request id, 7b), so each try is a new operation.
         */
        @Test
        void aVoidThatDidNotHappenIsTriedAgainAsANewOperation() {
            Run r = inVoid();

            for (int n = 1; n <= 6; n++) {
                assertThat(r.s.operationKey())
                        .isEqualTo(
                                AcquirerRequestIds.of(r.p.publicId(), AcquirerOperation.VOID, n));
                OperationFailureCode code =
                        n % 2 == 0
                                ? OperationFailureCode.NOT_PROCESSED
                                : OperationFailureCode.ACQUIRER_UNREACHABLE;
                r.reply(
                        new OperationFailedV1(
                                r.p.publicId(), AcquirerOperation.VOID, r.s.operationKey(), code));
                assertThat(r.s.currentCommandId()).isNull(); // nothing in flight until resent
                var again = (SagaCommand.Void) r.due().command();
                assertThat(again.acquirerRequestId())
                        .isEqualTo(
                                AcquirerRequestIds.of(
                                        r.p.publicId(), AcquirerOperation.VOID, n + 1));
                assertThat(again.authorizationRequestId())
                        .isEqualTo(r.key(AcquirerOperation.AUTHORIZE));
            }
            assertThat(r.s.status()).isEqualTo(SagaStatus.RUNNING);

            r.reply(new VoidSucceededV1(r.p.publicId(), r.s.operationKey(), Via.REQUEST));
            assertThat(r.s.status()).isEqualTo(SagaStatus.COMPLETED);
        }

        @Test
        void aDuplicateOfTheFailedReplyAfterMovingOnIsStale() {
            Run r = inVoid();
            String failedCommand = r.last.eventId();
            var failed =
                    r.failed(AcquirerOperation.VOID, OperationFailureCode.ACQUIRER_UNREACHABLE);
            r.reply(failed);

            assertThat(r.replyTo(failedCommand, failed).verdict())
                    .isEqualTo(Decision.Verdict.STALE);
        }

        @Test
        void aRefusedVoidNeedsAPerson() {
            Run r = inVoid();

            r.reply(
                    r.failed(
                            AcquirerOperation.VOID,
                            OperationFailureCode.ACQUIRER_REJECTED_REQUEST));

            assertThat(r.s.status()).isEqualTo(SagaStatus.STUCK);
            assertThat(r.s.stuckReason()).isEqualTo(PaymentSaga.VOID_REJECTED);
        }
    }

    /** 7d: the merchant captures a MANUAL payment (§5.1, P7-12). */
    @Nested
    class MerchantCapture {

        private Run authorizedManual() {
            Run r = new Run(CaptureMethod.MANUAL);
            r.reply(r.approved());
            return r;
        }

        private SagaCommand.Capture capture(Run r, long amount) {
            r.p.requestCapture(amount, Actor.apiKey(UUID.randomUUID()), r.now);
            var c = (SagaCommand.Capture) saga.capture(r.p, r.s, amount, r.now);
            r.last = c;
            return c;
        }

        @Test
        void aCaptureLeavesWaitingAndAwaitsTheBank() {
            Run r = authorizedManual();

            SagaCommand.Capture c = capture(r, 100_000);

            assertThat(c.acquirerRequestId()).isEqualTo(r.key(AcquirerOperation.CAPTURE));
            assertThat(c.authorizationRequestId()).isEqualTo(r.key(AcquirerOperation.AUTHORIZE));
            assertThat(c.amount()).isEqualTo(100_000);
            assertThat(r.s.step()).isEqualTo(SagaStep.CAPTURE);
            assertThat(r.s.status()).isEqualTo(SagaStatus.RUNNING);
            assertThat(r.s.nextAction()).isEqualTo(NextAction.AWAIT);
            assertThat(r.s.captureAmount()).isEqualTo(100_000L);
            assertThat(r.s.currentCommandId()).isEqualTo(PaymentSaga.uuid(c.eventId()));
        }

        /** P7-7 MANUAL: back to AUTHORIZED, and a retry is a new operation at the bank. */
        @Test
        void aCaptureAfterAFailedOneIsCaptureTwo() {
            Run r = authorizedManual();
            capture(r, 125_000);
            r.reply(
                    new CaptureFailedV1(
                            r.p.publicId(),
                            r.key(AcquirerOperation.CAPTURE),
                            "authorization_expired",
                            Via.REQUEST));
            assertThat(r.p.getStatus()).isEqualTo(PaymentStatus.AUTHORIZED);
            assertThat(r.s.status()).isEqualTo(SagaStatus.WAITING);

            SagaCommand.Capture again = capture(r, 125_000);

            assertThat(again.acquirerRequestId())
                    .isEqualTo(AcquirerRequestIds.of(r.p.publicId(), AcquirerOperation.CAPTURE, 2));
        }

        @Test
        void aSagaThatIsNotWaitingCanNotCapture() {
            Run r = new Run(CaptureMethod.AUTOMATIC).inCapture();

            assertThatThrownBy(() -> saga.capture(r.p, r.s, 1, r.now))
                    .isInstanceOf(IllegalStateException.class);
        }
    }

    /** 7d: cancel or expiry of an AUTHORIZED payment → final status now, void after (P7-6). */
    @Nested
    class ReleaseHold {

        private Run authorizedManual() {
            Run r = new Run(CaptureMethod.MANUAL);
            r.reply(r.approved());
            return r;
        }

        @Test
        void aCancelledAuthorizationIsVoidedThenTheSagaCompletes() {
            Run r = authorizedManual();
            assertThat(
                            r.p.cancel(
                                    CancellationReason.REQUESTED_BY_CUSTOMER,
                                    Actor.apiKey(UUID.randomUUID()),
                                    r.now))
                    .isTrue();

            var v = (SagaCommand.Void) saga.releaseHold(r.p, r.s, r.now);
            r.last = v;

            assertThat(v.acquirerRequestId()).isEqualTo(r.key(AcquirerOperation.VOID));
            assertThat(v.authorizationRequestId()).isEqualTo(r.key(AcquirerOperation.AUTHORIZE));
            assertThat(r.s.step()).isEqualTo(SagaStep.VOID);
            assertThat(r.s.nextAction()).isEqualTo(NextAction.AWAIT);
            r.reply(new VoidSucceededV1(r.p.publicId(), v.acquirerRequestId(), Via.REQUEST));
            assertThat(r.s.status()).isEqualTo(SagaStatus.COMPLETED);
            assertThat(r.p.getStatus()).isEqualTo(PaymentStatus.CANCELLED);
        }

        @Test
        void anExpiredAuthorizationIsVoided() {
            Run r = authorizedManual();
            assertThat(r.p.expire(r.p.getExpiresAt())).isTrue();

            var v = (SagaCommand.Void) saga.releaseHold(r.p, r.s, r.p.getExpiresAt());

            assertThat(v.acquirerRequestId()).isEqualTo(r.key(AcquirerOperation.VOID));
            assertThat(r.p.getStatus()).isEqualTo(PaymentStatus.EXPIRED);
        }

        @Test
        void onlyAWaitingSagaReleasesAHold() {
            Run r = new Run(CaptureMethod.MANUAL); // still waiting for the authorize reply

            assertThatThrownBy(() -> saga.releaseHold(r.p, r.s, r.now))
                    .isInstanceOf(IllegalStateException.class);
        }
    }

    /** §2.6, §2.8, F7-m: the bank reports a success on a payment Paystream already ended. */
    @Nested
    class LateSuccess {

        private Run declined() {
            Run r = new Run(CaptureMethod.AUTOMATIC);
            r.reply(
                    new AuthorizationDeclinedV1(
                            r.p.publicId(),
                            r.key(AcquirerOperation.AUTHORIZE),
                            "do_not_honor",
                            Via.REQUEST));
            return r;
        }

        @Test
        void anApprovalForADeclinedPaymentVoidsTheHold() {
            Run r = declined();

            Decision d = r.replyTo(PublicIds.newId(IdPrefix.EVENT), r.approved());

            assertThat(d.verdict()).isEqualTo(Decision.Verdict.DISCREPANCY);
            assertThat(d.discrepancy()).isEqualTo(Decision.Discrepancy.LATE_AUTHORIZATION);
            assertThat(d.changes()).isEmpty();
            var v = (SagaCommand.Void) d.command();
            assertThat(v.acquirerRequestId()).isEqualTo(r.key(AcquirerOperation.VOID));
            assertThat(r.p.getStatus()).isEqualTo(PaymentStatus.DECLINED); // the answer stands
            assertThat(r.s.step()).isEqualTo(SagaStep.VOID);
            assertThat(r.s.status()).isEqualTo(SagaStatus.RUNNING);
        }

        @Test
        void aSecondLateApprovalWhileVoidingIsStale() {
            Run r = declined();
            r.replyTo(PublicIds.newId(IdPrefix.EVENT), r.approved());

            Decision d = r.replyTo(PublicIds.newId(IdPrefix.EVENT), r.approved());

            assertThat(d.verdict()).isEqualTo(Decision.Verdict.STALE);
        }

        @Test
        void aLateApprovalForACancelledPaymentIsStaleItsHoldIsAlreadyReleased() {
            Run r = new Run(CaptureMethod.MANUAL);
            r.reply(r.approved());
            r.p.cancel(CancellationReason.DUPLICATE, Actor.apiKey(UUID.randomUUID()), r.now);
            r.last = saga.releaseHold(r.p, r.s, r.now);

            Decision d = r.replyTo(PublicIds.newId(IdPrefix.EVENT), r.approved());

            assertThat(d.verdict()).isEqualTo(Decision.Verdict.STALE);
        }

        @Test
        void aLateCaptureCanNotBeVoidedAndNeedsAPerson() {
            Run r = new Run(CaptureMethod.AUTOMATIC).inCapture();
            r.reply(
                    r.failed(
                            AcquirerOperation.CAPTURE,
                            OperationFailureCode.ACQUIRER_REJECTED_REQUEST));
            r.reply(
                    new VoidSucceededV1(
                            r.p.publicId(), r.key(AcquirerOperation.VOID), Via.REQUEST));

            Decision d = r.replyTo(PublicIds.newId(IdPrefix.EVENT), r.captured());

            assertThat(d.verdict()).isEqualTo(Decision.Verdict.DISCREPANCY);
            assertThat(d.discrepancy()).isEqualTo(Decision.Discrepancy.LATE_CAPTURE);
            assertThat(d.command()).isNull();
            assertThat(r.p.getStatus()).isEqualTo(PaymentStatus.CANCELLED);
            assertThat(r.s.status()).isEqualTo(SagaStatus.COMPLETED);
        }

        @Test
        void aCaptureSuccessBeforeAnyAuthorizationIsOutOfOrderNotLate() {
            Run r = new Run(CaptureMethod.AUTOMATIC); // still AUTHORIZATION_PENDING

            Decision d = r.replyTo(PublicIds.newId(IdPrefix.EVENT), r.captured());

            assertThat(d.verdict()).isEqualTo(Decision.Verdict.STALE);
            assertThat(r.p.getStatus()).isEqualTo(PaymentStatus.AUTHORIZATION_PENDING);
        }

        @Test
        void aCurrentCaptureSuccessIsNoDiscrepancy() {
            Run r = new Run(CaptureMethod.AUTOMATIC).inCapture();

            assertThat(r.reply(r.captured()).verdict()).isEqualTo(Decision.Verdict.APPLIED);
        }
    }

    /**
     * 9d: reconciliation.outcome_resolved, correlated by request id, not causation (design §15).
     */
    @Nested
    class Resolution {

        @Test
        void aStuckAuthorizeResolvedApprovedContinuesToCapture() {
            Run r = new Run(CaptureMethod.AUTOMATIC).stuckInAuthorize();

            Decision d = r.resolve(r.approvedFromFile());

            assertThat(d.verdict()).isEqualTo(Decision.Verdict.APPLIED);
            assertThat(d.changes()).hasSize(2);
            assertThat(d.changes().get(0)).isInstanceOf(Authorized.class);
            assertThat(d.changes().get(1)).isInstanceOf(CapturePending.class);
            assertThat(d.command()).isInstanceOf(SagaCommand.Capture.class);
            assertThat(r.p.getStatus()).isEqualTo(PaymentStatus.CAPTURE_PENDING);
            assertThat(r.s.status()).isEqualTo(SagaStatus.RUNNING);
            assertThat(r.s.stuckReason()).isNull();
        }

        @Test
        void aStuckAuthorizeTheBankNeverProcessedIsDeclined() {
            Run r = new Run(CaptureMethod.AUTOMATIC).stuckInAuthorize();

            Decision d =
                    r.resolve(
                            r.failed(
                                    AcquirerOperation.AUTHORIZE,
                                    OperationFailureCode.NOT_PROCESSED));

            assertThat(d.changes()).containsExactly(new Declined("acquirer_not_processed"));
            assertThat(r.p.getStatus()).isEqualTo(PaymentStatus.DECLINED);
            assertThat(r.s.status()).isEqualTo(SagaStatus.COMPLETED);
        }

        @Test
        void aResolutionArrivingBeforeTheInquiryAnswerIsAppliedAndTheAnswerIsThenStale() {
            Run r = new Run(CaptureMethod.MANUAL);
            r.reply(r.unknown(AcquirerOperation.AUTHORIZE));
            r.due(); // an inquiry is out

            r.resolve(r.approvedFromFile());
            Decision answer = r.replyTo(r.last.eventId(), r.approved());

            assertThat(r.p.getStatus()).isEqualTo(PaymentStatus.AUTHORIZED);
            assertThat(answer.verdict()).isEqualTo(Decision.Verdict.STALE);
        }

        @Test
        void aResolutionOfAnotherOperationIsStale() {
            Run r = new Run(CaptureMethod.AUTOMATIC).stuckInAuthorize();

            Decision d =
                    r.resolve(r.failed(AcquirerOperation.VOID, OperationFailureCode.NOT_PROCESSED));

            assertThat(d.verdict()).isEqualTo(Decision.Verdict.STALE);
            assertThat(r.s.status()).isEqualTo(SagaStatus.STUCK);
        }

        @Test
        void aRedeliveredResolutionAfterItWasAppliedIsStale() {
            Run r = new Run(CaptureMethod.MANUAL).stuckInAuthorize();
            r.resolve(r.approvedFromFile());

            Decision again = r.resolve(r.approvedFromFile());

            assertThat(again.verdict()).isEqualTo(Decision.Verdict.STALE);
            assertThat(r.p.getStatus()).isEqualTo(PaymentStatus.AUTHORIZED);
        }

        @Test
        void aResolutionAfterTheSagaFinishedIsStale() {
            Run r = new Run(CaptureMethod.AUTOMATIC).inCapture();
            r.reply(r.captured());

            Decision d =
                    r.resolve(
                            new CaptureSucceededV1(
                                    r.p.publicId(),
                                    r.key(AcquirerOperation.CAPTURE),
                                    125_000,
                                    "INR",
                                    "acq_ref_2",
                                    Via.INQUIRY));

            assertThat(d.verdict()).isEqualTo(Decision.Verdict.STALE);
        }

        @Test
        void theBankApprovedWhatWeDeclinedTheHoldIsVoided() {
            Run r = new Run(CaptureMethod.AUTOMATIC);
            r.reply(
                    new AuthorizationDeclinedV1(
                            r.p.publicId(),
                            r.key(AcquirerOperation.AUTHORIZE),
                            "do_not_honor",
                            Via.REQUEST));

            Decision d = r.resolve(r.approvedFromFile());

            assertThat(d.verdict()).isEqualTo(Decision.Verdict.DISCREPANCY);
            assertThat(d.discrepancy()).isEqualTo(Decision.Discrepancy.LATE_AUTHORIZATION);
            assertThat(d.command()).isInstanceOf(SagaCommand.Void.class);
            assertThat(r.p.getStatus()).isEqualTo(PaymentStatus.DECLINED);
        }
    }

    @Test
    void anAlarmWithNothingToSendIsRefused() {
        Run r = new Run(CaptureMethod.AUTOMATIC); // AWAIT: a reply is expected, nothing to send

        assertThatThrownBy(() -> saga.onDue(r.p, r.s, T0.plus(OVERDUE)))
                .isInstanceOf(IllegalStateException.class);
    }

    // --- fixtures --------------------------------------------------------------------------

    private static Payment payment(CaptureMethod method) {
        return Payment.create(
                UUID.randomUUID(),
                false,
                new Payment.Details(
                        Money.of(125_000, Currency.INR),
                        method,
                        "card",
                        "tok_visa",
                        null,
                        null,
                        null,
                        null),
                Actor.apiKey(UUID.randomUUID()),
                T0.minusSeconds(60),
                Duration.ofMinutes(30));
    }

    private static EventEnvelope envelope(EventPayload data, String causationId) {
        return EventEnvelope.builder(data)
                .aggregateVersion(1)
                .merchantId(PublicIds.newId(IdPrefix.MERCHANT))
                .livemode(false)
                .occurredAt(T0)
                .producer("authorization-service")
                .correlationId(null)
                .causationId(causationId)
                .build();
    }

    private static List<Duration> durations(long... seconds) {
        return java.util.Arrays.stream(seconds).mapToObj(Duration::ofSeconds).toList();
    }
}
