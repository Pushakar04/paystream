package com.paystream.ledger.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.paystream.common.id.IdPrefix;
import com.paystream.common.id.PublicIds;
import com.paystream.common.id.UuidV7;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class PostingRulesTest {

    static final String MERCHANT = PublicIds.newId(IdPrefix.MERCHANT);
    static final Instant CAPTURED_AT = Instant.parse("2026-12-16T10:15:30.123Z");

    static CaptureFact capture(long amount, String currency, boolean live) {
        return new CaptureFact(
                PublicIds.newId(IdPrefix.PAYMENT),
                MERCHANT,
                amount,
                currency,
                live,
                CAPTURED_AT,
                PublicIds.newId(IdPrefix.EVENT));
    }

    static JournalEntry post(CaptureFact fact, int bps) {
        return PostingRules.capture(UuidV7.next(), fact, new FeeSchedule(bps));
    }

    @Test
    void aCaptureIsBookedAsReceivableAgainstPayableAndFee() {
        CaptureFact fact = capture(125_000, "INR", false);

        JournalEntry e = post(fact, 200);

        assertThat(e.lines())
                .containsExactly(
                        Line.debit(
                                AccountKey.platform(AccountType.ACQUIRER_RECEIVABLE, "INR", false),
                                125_000),
                        Line.credit(
                                AccountKey.merchant(
                                        AccountType.MERCHANT_PAYABLE, MERCHANT, "INR", false),
                                122_500),
                        Line.credit(
                                AccountKey.platform(AccountType.FEE_REVENUE, "INR", false), 2_500));
        assertThat(e.total()).isEqualTo(125_000);
        assertThat(e.idempotencyKey()).isEqualTo("payment_capture:" + fact.paymentId());
        assertThat(e.effectiveAt()).isEqualTo(CAPTURED_AT); // when the money moved
        assertThat(e.lines().get(1).account().code())
                .isEqualTo("merchant_payable:" + MERCHANT + ":INR:test");
    }

    @Test
    void onlyTheMerchantAccountKeepsARunningBalance() {
        JournalEntry e = post(capture(125_000, "INR", true), 200);

        assertThat(e.runningBalanceChanges())
                .containsExactly(
                        java.util.Map.entry(
                                AccountKey.merchant(
                                        AccountType.MERCHANT_PAYABLE, MERCHANT, "INR", true),
                                122_500L));
    }

    @ParameterizedTest(name = "{0} minor units at {1} bps → fee {2}, {3} lines")
    @CsvSource({
        "125000, 200, 2500, 3", // design §2.5 table
        "1001,   200,   20, 3", // 20.02 rounds down
        "1,      200,    0, 2", // 0.02 → no fee line
        "25,     200,    1, 3", // 0.5 rounds half up
        "24,     200,    0, 2", // 0.48 rounds down
        "1000,   0,      0, 2", // no fee at all
        "1000,   10000, 1000, 2" // 100%: nothing for the merchant, no payable line
    })
    void feeRounding(long amount, int bps, long fee, int lines) {
        JournalEntry e = post(capture(amount, "INR", false), bps);

        assertThat(new FeeSchedule(bps).feeOn(amount)).isEqualTo(fee);
        assertThat(e.lines()).hasSize(lines);
        assertThat(e.total()).isEqualTo(amount);
    }

    @Test
    void yenHasNoMinorUnitButTheRuleIsTheSame() {
        assertThat(post(capture(1_000, "JPY", false), 200).lines())
                .extracting(Line::amount)
                .containsExactly(1_000L, 980L, 20L);
    }

    @Test
    void feeRatesOutsideZeroToHundredPercentAreRefused() {
        assertThatThrownBy(() -> new FeeSchedule(-1)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new FeeSchedule(10_001))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void theHugestAmountDoesNotOverflowTheFee() {
        assertThat(new FeeSchedule(10_000).feeOn(Long.MAX_VALUE)).isEqualTo(Long.MAX_VALUE);
        assertThat(new FeeSchedule(5_000).feeOn(Long.MAX_VALUE))
                .isEqualTo(Long.MAX_VALUE / 2 + 1); // x.5 rounds up
    }

    @Test
    void aZeroOrNegativeCaptureIsRefused() {
        assertThatThrownBy(() -> post(capture(0, "INR", false), 200))
                .isInstanceOf(LedgerViolation.class);
        assertThatThrownBy(() -> post(capture(-5, "INR", false), 200))
                .isInstanceOf(LedgerViolation.class);
    }

    @Test
    void aMalformedCurrencyIsRefused() {
        assertThatThrownBy(() -> post(capture(100, "inr", false), 200))
                .isInstanceOf(LedgerViolation.class)
                .hasMessageContaining("ISO 4217");
    }

    // --- refunds (Phase 9 design §2.6, P9-6) ---------------------------------------------------

    static RefundFact refund(long amount) {
        return new RefundFact(
                PublicIds.newId(IdPrefix.REFUND),
                PublicIds.newId(IdPrefix.PAYMENT),
                MERCHANT,
                amount,
                "INR",
                false,
                CAPTURED_AT,
                PublicIds.newId(IdPrefix.EVENT));
    }

    @Test
    void aRefundTakesFromThePayableAndTheReceivableAndKeepsTheFee() {
        RefundFact fact = refund(40_000);

        JournalEntry e = PostingRules.refund(UuidV7.next(), fact);

        assertThat(e.type()).isEqualTo(EntryType.PAYMENT_REFUND);
        assertThat(e.lines())
                .containsExactly(
                        Line.debit(
                                AccountKey.merchant(
                                        AccountType.MERCHANT_PAYABLE, MERCHANT, "INR", false),
                                40_000),
                        Line.credit(
                                AccountKey.platform(AccountType.ACQUIRER_RECEIVABLE, "INR", false),
                                40_000));
        assertThat(e.idempotencyKey()).isEqualTo("payment_refund:" + fact.refundId());
        assertThat(e.referenceId()).isEqualTo(fact.paymentId());
        assertThat(e.runningBalanceChanges())
                .containsExactly(
                        java.util.Map.entry(
                                AccountKey.merchant(
                                        AccountType.MERCHANT_PAYABLE, MERCHANT, "INR", false),
                                -40_000L));
    }

    @Test
    void aRefundOfNothingIsRefused() {
        assertThatThrownBy(() -> PostingRules.refund(UuidV7.next(), refund(0)))
                .isInstanceOf(LedgerViolation.class);
    }
}
