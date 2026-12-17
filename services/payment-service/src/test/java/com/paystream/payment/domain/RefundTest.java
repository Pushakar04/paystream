package com.paystream.payment.domain;

import static com.paystream.payment.domain.RefundPropertyTest.captured;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.paystream.common.error.ErrorCode;
import com.paystream.common.error.PaystreamException;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class RefundTest {

    private static final Instant T1 = Instant.parse("2026-12-20T11:00:00Z");

    @Test
    void aReservationCreatesAPendingRefundNumberedWithinItsPayment() {
        Payment p = captured(125_000);
        int versionBefore = p.getVersion();

        Refund first = p.reserveRefund(40_000L, RefundReason.DUPLICATE, "{\"rma\":\"R-1\"}", T1);
        Refund second = p.reserveRefund(null, null, null, T1);

        assertThat(first.getPaymentId()).isEqualTo(p.getId());
        assertThat(first.getMerchantId()).isEqualTo(p.getMerchantId());
        assertThat(first.getCurrency()).isEqualTo(Currency.INR);
        assertThat(first.getSequence()).isEqualTo(1);
        assertThat(first.getReason()).isEqualTo(RefundReason.DUPLICATE);
        assertThat(first.publicId()).startsWith("re_");
        assertThat(second.getSequence()).isEqualTo(2);
        assertThat(second.amount().minorUnits()).isEqualTo(85_000); // everything left
        assertThat(p.amountRefundPending().minorUnits()).isEqualTo(125_000);
        assertThat(p.getStatus()).isEqualTo(PaymentStatus.CAPTURED); // nothing moved yet
        assertThat(p.getUpdatedAt()).isEqualTo(T1);
        assertThat(p.getVersion()).isEqualTo(versionBefore); // JPA bumps it at flush
    }

    @Test
    void onlyCapturedMoneyCanBeRefunded() {
        Payment authorized = captured(125_000);
        Payment created = PaymentTest.newPayment();

        assertThatThrownBy(() -> created.reserveRefund(1L, null, null, T1))
                .isInstanceOfSatisfying(
                        PaystreamException.class,
                        e -> {
                            assertThat(e.errorCode()).isEqualTo(ErrorCode.REFUND_NOT_ALLOWED);
                            assertThat(e.getMessage()).contains("CREATED");
                        });
        authorized.refundSucceeded(authorized.reserveRefund(null, null, null, T1), T1, null);
        assertThatThrownBy(() -> authorized.reserveRefund(1L, null, null, T1))
                .hasMessageContaining("already fully refunded");
    }

    @Test
    void successMovesTheReservationAndRecordsTheTransition() {
        Payment p = captured(125_000);
        Refund r = p.reserveRefund(40_000L, null, null, T1);
        UUID reply = UUID.randomUUID();

        p.refundSucceeded(r, T1.plusSeconds(3), reply);

        assertThat(p.getStatus()).isEqualTo(PaymentStatus.PARTIALLY_REFUNDED);
        assertThat(p.amountRefunded().minorUnits()).isEqualTo(40_000);
        assertThat(p.amountRefundPending().minorUnits()).isZero();
        assertThat(r.getStatus()).isEqualTo(RefundStatus.SUCCEEDED);
        assertThat(r.getCompletedAt()).isEqualTo(T1.plusSeconds(3));
        assertThat(p.history().getLast().toStatus()).isEqualTo(PaymentStatus.PARTIALLY_REFUNDED);
        assertThat(p.history().getLast().causationEventId()).isEqualTo(reply);
    }

    @Test
    void failureReleasesTheReservationAndLeavesTheStatus() {
        Payment p = captured(125_000);
        Refund r = p.reserveRefund(40_000L, null, null, T1);

        p.refundFailed(r, "refund_declined", T1);

        assertThat(p.getStatus()).isEqualTo(PaymentStatus.CAPTURED);
        assertThat(p.amountRefundable().minorUnits()).isEqualTo(125_000);
        assertThat(r.getStatus()).isEqualTo(RefundStatus.FAILED);
        assertThat(r.getFailureCode()).isEqualTo("refund_declined");
    }

    @Test
    void anOutcomeIsAppliedOnceAndOnlyToItsOwnPayment() {
        Payment p = captured(125_000);
        Payment other = captured(125_000);
        Refund r = p.reserveRefund(40_000L, null, null, T1);

        assertThatThrownBy(() -> other.refundSucceeded(r, T1, null))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("does not match");
        p.refundSucceeded(r, T1, null);
        assertThatThrownBy(() -> p.refundSucceeded(r, T1, null))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> p.refundFailed(r, "late", T1))
                .isInstanceOf(IllegalStateException.class);
        assertThat(p.amountRefunded().minorUnits()).isEqualTo(40_000);
        assertThat(other.amountRefundPending().minorUnits()).isZero();
    }

    @Test
    void reasonsHaveLowerCaseApiValues() {
        assertThat(RefundReason.fromApiValue("requested_by_customer"))
                .contains(RefundReason.REQUESTED_BY_CUSTOMER);
        assertThat(RefundReason.fromApiValue("REQUESTED_BY_CUSTOMER")).isEmpty();
        assertThat(
                        String.join(
                                "|",
                                java.util.Arrays.stream(RefundReason.values())
                                        .map(RefundReason::apiValue)
                                        .toList()))
                .isEqualTo(RefundReason.API_PATTERN);
    }
}
