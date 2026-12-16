package com.paystream.payment.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.paystream.common.error.ErrorCode;
import com.paystream.common.error.PaystreamException;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class PaymentTest {

    private static final Instant T0 = Instant.parse("2026-12-14T10:15:30.123456Z");
    private static final Duration EXPIRY = Duration.ofMinutes(30);
    private static final Actor KEY = Actor.apiKey(UUID.randomUUID());

    static Payment newPayment() {
        return Payment.create(
                UUID.randomUUID(),
                false,
                new Payment.Details(
                        Money.of(125000, Currency.INR),
                        CaptureMethod.AUTOMATIC,
                        "card",
                        "tok_success",
                        "order-78123",
                        "2x Running shoes",
                        "cust-551",
                        "{\"channel\":\"web\"}"),
                KEY,
                T0,
                EXPIRY);
    }

    @Test
    void createdPaymentStartsItsHistory() {
        Payment p = newPayment();
        assertThat(p.getStatus()).isEqualTo(PaymentStatus.CREATED);
        assertThat(p.getExpiresAt()).isEqualTo(T0.plus(EXPIRY));
        assertThat(p.publicId()).startsWith("pay_");
        assertThat(p.amountCapturable()).isEqualTo(Money.zero(Currency.INR));
        assertThat(p.history())
                .singleElement()
                .satisfies(h -> {
                    assertThat(h.fromStatus()).isNull();
                    assertThat(h.toStatus()).isEqualTo(PaymentStatus.CREATED);
                    assertThat(h.actor()).isEqualTo(KEY);
                });
    }

    @Test
    void zeroAmountIsRejected() {
        assertThatThrownBy(() ->
                        new Payment.Details(
                                Money.zero(Currency.INR),
                                CaptureMethod.AUTOMATIC,
                                "card",
                                "tok_x",
                                null,
                                null,
                                null,
                                null))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void cancelRecordsReasonTimeAndHistory() {
        Payment p = newPayment();
        Instant t1 = T0.plusSeconds(60);
        p.cancel(CancellationReason.DUPLICATE, KEY, t1);
        assertThat(p.getStatus()).isEqualTo(PaymentStatus.CANCELLED);
        assertThat(p.getCancellationReason()).isEqualTo(CancellationReason.DUPLICATE);
        assertThat(p.getCancelledAt()).isEqualTo(t1);
        assertThat(p.getUpdatedAt()).isEqualTo(t1);
        assertThat(p.history()).hasSize(2);
        assertThat(p.history().get(1).fromStatus()).isEqualTo(PaymentStatus.CREATED);
        assertThat(p.history().get(1).reason()).isEqualTo("duplicate");
    }

    @Test
    void expireOnlyAfterExpiresAtAndAsSystem() {
        Payment p = newPayment();
        assertThatThrownBy(() -> p.expire(T0.plus(EXPIRY).minusNanos(1000)))
                .isInstanceOf(IllegalStateException.class);
        p.expire(T0.plus(EXPIRY));
        assertThat(p.getStatus()).isEqualTo(PaymentStatus.EXPIRED);
        assertThat(p.history().getLast().actor()).isEqualTo(Actor.system());
    }

    @Test
    void terminalStatesAbsorbFurtherChanges() {
        Payment cancelled = newPayment();
        cancelled.cancel(CancellationReason.ABANDONED, KEY, T0);
        assertInvalidTransition(() -> cancelled.cancel(CancellationReason.ABANDONED, KEY, T0));
        assertInvalidTransition(() -> cancelled.expire(T0.plus(EXPIRY)));

        Payment expired = newPayment();
        expired.expire(T0.plus(EXPIRY));
        assertInvalidTransition(() -> expired.cancel(CancellationReason.ABANDONED, KEY, T0));
        assertThat(expired.history()).hasSize(2); // failed attempts leave no trace
    }

    private static void assertInvalidTransition(Runnable action) {
        assertThatThrownBy(action::run)
                .isInstanceOf(PaystreamException.class)
                .satisfies(e ->
                        assertThat(((PaystreamException) e).errorCode())
                                .isEqualTo(ErrorCode.INVALID_STATE_TRANSITION));
    }

    // --- Phase 7 ---------------------------------------------------------------------------------

    private static Payment.Authorization auth(long amount, Currency currency) {
        return new Payment.Authorization(amount, currency, "A1B2C3", "acq_1", "visa", "4242");
    }

    @Test
    void confirmBeforeExpiryGoesPending() {
        Payment p = newPayment();

        p.confirm(KEY, T0.plusSeconds(60));

        assertThat(p.getStatus()).isEqualTo(PaymentStatus.AUTHORIZATION_PENDING);
        assertThat(p.history().getLast().reason()).isEqualTo("confirmed");
    }

    /** The Phase 3 promise: past expires_at it is expired, whether the sweeper ran or not. */
    @Test
    void confirmAtOrAfterExpiryIsPaymentExpiredNotAConflict() {
        Payment p = newPayment();

        assertThatThrownBy(() -> p.confirm(KEY, T0.plus(EXPIRY)))
                .isInstanceOfSatisfying(
                        PaystreamException.class,
                        e -> assertThat(e.errorCode()).isEqualTo(ErrorCode.PAYMENT_EXPIRED));
        assertThat(p.getStatus()).isEqualTo(PaymentStatus.CREATED);
    }

    @Test
    void confirmTwiceIsAConflict() {
        Payment p = newPayment();
        p.confirm(KEY, T0);

        assertThatThrownBy(() -> p.confirm(KEY, T0))
                .isInstanceOfSatisfying(
                        PaystreamException.class,
                        e ->
                                assertThat(e.errorCode())
                                        .isEqualTo(ErrorCode.INVALID_STATE_TRANSITION));
    }

    @Test
    void anAuthorizationTheBankCouldNotHaveGivenIsRefused() {
        Payment p = newPayment();
        p.confirm(KEY, T0);
        UUID reply = UUID.randomUUID();

        assertThatThrownBy(() -> p.authorized(auth(125_001, Currency.INR), T0, EXPIRY, reply))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> p.authorized(auth(125_000, Currency.USD), T0, EXPIRY, reply))
                .isInstanceOf(IllegalStateException.class);
        assertThat(p.getStatus()).isEqualTo(PaymentStatus.AUTHORIZATION_PENDING);
    }

    @Test
    void anAuthorizationRecordsTheReplyThatCausedIt() {
        Payment p = newPayment();
        p.confirm(KEY, T0);
        UUID reply = UUID.randomUUID();

        p.authorized(auth(125_000, Currency.INR), T0.plusSeconds(1), Duration.ofDays(7), reply);

        StatusChange last = p.history().getLast();
        assertThat(last.toStatus()).isEqualTo(PaymentStatus.AUTHORIZED);
        assertThat(last.actor()).isEqualTo(Actor.system());
        assertThat(last.causationEventId()).isEqualTo(reply);
        assertThat(p.getExpiresAt()).isEqualTo(T0.plusSeconds(1).plus(Duration.ofDays(7)));
        assertThat(p.amountCapturable().minorUnits()).isEqualTo(125_000);
    }

    @Test
    void aCaptureCanNotExceedTheAuthorization() {
        Payment p = newPayment();
        p.confirm(KEY, T0);
        p.authorized(auth(100_000, Currency.INR), T0, EXPIRY, UUID.randomUUID());

        assertThatThrownBy(() -> p.capturePending(100_001, T0, UUID.randomUUID()))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void onlyPaystreamCancelsAfterAFailedCaptureAndOnlyForAutomatic() {
        Payment manual =
                Payment.create(
                        UUID.randomUUID(),
                        false,
                        new Payment.Details(
                                Money.of(125000, Currency.INR),
                                CaptureMethod.MANUAL,
                                "card",
                                "tok_success",
                                null,
                                null,
                                null,
                                null),
                        KEY,
                        T0,
                        EXPIRY);
        manual.confirm(KEY, T0);
        manual.authorized(auth(125_000, Currency.INR), T0, EXPIRY, UUID.randomUUID());

        assertThatThrownBy(() -> manual.cancelAfterCaptureFailure(T0, UUID.randomUUID()))
                .isInstanceOf(IllegalStateException.class);
        assertThat(CancellationReason.fromApiValue("capture_failed")).isEmpty();
    }

    // --- Phase 7d: merchant capture, cancel and expiry of an authorization ----------------------

    private static Payment authorized(CaptureMethod method) {
        Payment p =
                Payment.create(
                        UUID.randomUUID(),
                        false,
                        new Payment.Details(
                                Money.of(125000, Currency.INR),
                                method,
                                "card",
                                "tok_visa",
                                null,
                                null,
                                null,
                                null),
                        KEY,
                        T0,
                        EXPIRY);
        p.confirm(KEY, T0);
        p.authorized(auth(125_000, Currency.INR), T0, Duration.ofDays(7), UUID.randomUUID());
        return p;
    }

    private static void assertCode(Runnable action, ErrorCode code) {
        assertThatThrownBy(action::run)
                .isInstanceOfSatisfying(
                        PaystreamException.class, e -> assertThat(e.errorCode()).isEqualTo(code));
    }

    @Test
    void theMerchantCapturesAManualAuthorization() {
        Payment p = authorized(CaptureMethod.MANUAL);

        p.requestCapture(100_000, KEY, T0.plusSeconds(5));

        assertThat(p.getStatus()).isEqualTo(PaymentStatus.CAPTURE_PENDING);
        StatusChange last = p.history().getLast();
        assertThat(last.actor()).isEqualTo(KEY); // the merchant did it, not Paystream
        assertThat(last.reason()).isEqualTo("capture_requested");
    }

    @Test
    void captureRulesFromWrongPaymentToWrongAmount() {
        Instant now = T0.plusSeconds(5);
        // AUTOMATIC: CAPTURE_NOT_ALLOWED whatever the status
        assertCode(() -> newPayment().requestCapture(1, KEY, now), ErrorCode.CAPTURE_NOT_ALLOWED);
        assertCode(
                () -> authorized(CaptureMethod.AUTOMATIC).requestCapture(1, KEY, now),
                ErrorCode.CAPTURE_NOT_ALLOWED);
        Payment manual = authorized(CaptureMethod.MANUAL);
        Payment notYet = authorized(CaptureMethod.MANUAL);
        notYet.cancel(CancellationReason.DUPLICATE, KEY, now);
        assertCode(() -> notYet.requestCapture(1, KEY, now), ErrorCode.INVALID_STATE_TRANSITION);
        assertCode(
                () -> manual.requestCapture(1, KEY, manual.getExpiresAt()),
                ErrorCode.PAYMENT_EXPIRED);
        assertCode(() -> manual.requestCapture(0, KEY, now), ErrorCode.AMOUNT_EXCEEDS_CAPTURABLE);
        assertCode(
                () -> manual.requestCapture(125_001, KEY, now),
                ErrorCode.AMOUNT_EXCEEDS_CAPTURABLE);
        assertThat(manual.getStatus()).isEqualTo(PaymentStatus.AUTHORIZED);

        manual.requestCapture(125_000, KEY, now); // all of it is fine
        assertThat(manual.getStatus()).isEqualTo(PaymentStatus.CAPTURE_PENDING);
    }

    @Test
    void cancelAndExpirySayWhetherAHoldMustBeReleased() {
        assertThat(newPayment().cancel(CancellationReason.DUPLICATE, KEY, T0)).isFalse();
        assertThat(authorized(CaptureMethod.MANUAL).cancel(CancellationReason.DUPLICATE, KEY, T0))
                .isTrue();

        Payment created = newPayment();
        assertThat(created.expire(created.getExpiresAt())).isFalse();
        Payment manual = authorized(CaptureMethod.MANUAL);
        assertThatThrownBy(() -> manual.expire(manual.getExpiresAt().minusNanos(1000)))
                .isInstanceOf(IllegalStateException.class);
        assertThat(manual.expire(manual.getExpiresAt())).isTrue();
        assertThat(manual.history().getLast().actor()).isEqualTo(Actor.system());
    }

    /** Semantic lock (§5.1): an outcome in flight can't be cancelled until it lands. */
    @Test
    void aPaymentInFlightCanNotBeCancelledOrExpired() {
        Payment pending = newPayment();
        pending.confirm(KEY, T0);
        assertInvalidTransition(() -> pending.cancel(CancellationReason.DUPLICATE, KEY, T0));
        assertInvalidTransition(() -> pending.expire(pending.getExpiresAt()));

        Payment capturing = authorized(CaptureMethod.MANUAL);
        capturing.requestCapture(1, KEY, T0);
        assertInvalidTransition(() -> capturing.cancel(CancellationReason.DUPLICATE, KEY, T0));
    }
}
