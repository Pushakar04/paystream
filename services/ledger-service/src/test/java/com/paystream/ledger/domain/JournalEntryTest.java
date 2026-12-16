package com.paystream.ledger.domain;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.paystream.common.id.IdPrefix;
import com.paystream.common.id.PublicIds;
import com.paystream.common.id.UuidV7;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Every way an entry can break the rules of the books is refused at construction (§2.3). */
class JournalEntryTest {

    static final String MERCHANT = PublicIds.newId(IdPrefix.MERCHANT);
    static final AccountKey RECEIVABLE =
            AccountKey.platform(AccountType.ACQUIRER_RECEIVABLE, "INR", false);
    static final AccountKey PAYABLE =
            AccountKey.merchant(AccountType.MERCHANT_PAYABLE, MERCHANT, "INR", false);
    static final AccountKey FEES = AccountKey.platform(AccountType.FEE_REVENUE, "INR", false);

    static JournalEntry entry(List<Line> lines) {
        return new JournalEntry(
                UuidV7.next(),
                EntryType.PAYMENT_CAPTURE,
                PublicIds.newId(IdPrefix.PAYMENT),
                MERCHANT,
                "payment_capture:test",
                PublicIds.newId(IdPrefix.EVENT),
                "INR",
                false,
                "test",
                Instant.now(),
                lines);
    }

    @Test
    void aBalancedEntryIsAccepted() {
        assertThatCode(() ->
                        entry(
                                List.of(
                                        Line.debit(RECEIVABLE, 100),
                                        Line.credit(PAYABLE, 98),
                                        Line.credit(FEES, 2))))
                .doesNotThrowAnyException();
    }

    @Test
    void debitsMustEqualCredits() {
        assertThatThrownBy(
                        () -> entry(List.of(Line.debit(RECEIVABLE, 100), Line.credit(PAYABLE, 99))))
                .isInstanceOf(LedgerViolation.class)
                .hasMessageContaining("doesn't balance: debits 100 != credits 99");
    }

    @Test
    void oneLineIsNotAnEntry() {
        assertThatThrownBy(() -> entry(List.of(Line.debit(RECEIVABLE, 100))))
                .isInstanceOf(LedgerViolation.class)
                .hasMessageContaining("at least 2 lines");
    }

    @Test
    void allDebitsDoNotBalanceEvenWithTwoLines() {
        assertThatThrownBy(() -> entry(List.of(Line.debit(RECEIVABLE, 5), Line.debit(FEES, 5))))
                .isInstanceOf(LedgerViolation.class);
    }

    @Test
    void amountsArePositiveTheDirectionCarriesTheSign() {
        assertThatThrownBy(() -> Line.credit(PAYABLE, 0)).isInstanceOf(LedgerViolation.class);
        assertThatThrownBy(() -> Line.debit(PAYABLE, -1)).isInstanceOf(LedgerViolation.class);
    }

    @Test
    void oneCurrencyPerEntry() {
        AccountKey usd = AccountKey.platform(AccountType.FEE_REVENUE, "USD", false);
        assertThatThrownBy(() -> entry(List.of(Line.debit(RECEIVABLE, 100), Line.credit(usd, 100))))
                .isInstanceOf(LedgerViolation.class)
                .hasMessageContaining("currency");
    }

    @Test
    void testAndLiveMoneyNeverMeetInOneEntry() {
        AccountKey live = AccountKey.platform(AccountType.FEE_REVENUE, "INR", true);
        assertThatThrownBy(
                        () -> entry(List.of(Line.debit(RECEIVABLE, 100), Line.credit(live, 100))))
                .isInstanceOf(LedgerViolation.class)
                .hasMessageContaining("other mode");
    }

    @Test
    void aPaymentCanNotCreditAnotherMerchant() {
        AccountKey other =
                AccountKey.merchant(
                        AccountType.MERCHANT_PAYABLE,
                        PublicIds.newId(IdPrefix.MERCHANT),
                        "INR",
                        false);
        assertThatThrownBy(
                        () -> entry(List.of(Line.debit(RECEIVABLE, 100), Line.credit(other, 100))))
                .isInstanceOf(LedgerViolation.class)
                .hasMessageContaining("another merchant");
    }

    @Test
    void anOverflowFailsInsteadOfWrappingIntoABalance() {
        assertThatThrownBy(() ->
                        entry(
                                List.of(
                                        Line.debit(RECEIVABLE, Long.MAX_VALUE),
                                        Line.debit(FEES, 2),
                                        Line.credit(PAYABLE, 1))))
                .isInstanceOf(ArithmeticException.class);
    }

    @Test
    void platformAndMerchantAccountsAreToldApart() {
        assertThatThrownBy(
                        () -> AccountKey.merchant(AccountType.FEE_REVENUE, MERCHANT, "INR", false))
                .isInstanceOf(LedgerViolation.class);
        assertThatThrownBy(() -> AccountKey.platform(AccountType.MERCHANT_PAYABLE, "INR", false))
                .isInstanceOf(Exception.class);
    }
}
