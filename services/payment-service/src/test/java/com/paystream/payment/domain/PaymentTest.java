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
}
