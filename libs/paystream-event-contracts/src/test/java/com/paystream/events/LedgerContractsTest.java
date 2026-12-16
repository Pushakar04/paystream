package com.paystream.events;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.paystream.common.id.IdPrefix;
import com.paystream.common.id.PublicIds;
import com.paystream.events.ledger.LedgerDirection;
import com.paystream.events.ledger.LedgerEntryPostedV1;
import com.paystream.events.ledger.LedgerEntryType;
import com.paystream.events.ledger.LedgerLine;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;

/** {@code ledger.entry_posted} refuses a payload whose numbers don't add up (Phase 8 §5.3). */
class LedgerContractsTest {

    static final String MERCHANT = PublicIds.newId(IdPrefix.MERCHANT);
    static final LedgerLine RECEIVABLE =
            new LedgerLine("acquirer_receivable:INR:test", LedgerDirection.DEBIT, 100);
    static final LedgerLine PAYABLE =
            new LedgerLine(
                    "merchant_payable:" + MERCHANT + ":INR:test", LedgerDirection.CREDIT, 98);
    static final LedgerLine FEE = new LedgerLine("fee_revenue:INR:test", LedgerDirection.CREDIT, 2);

    static LedgerEntryPostedV1 posted(long amount, long fee, long net, List<LedgerLine> lines) {
        return new LedgerEntryPostedV1(
                PublicIds.newId(IdPrefix.JOURNAL_ENTRY),
                LedgerEntryType.PAYMENT_CAPTURE,
                PublicIds.newId(IdPrefix.PAYMENT),
                "INR",
                amount,
                fee,
                net,
                lines,
                Instant.parse("2026-12-16T10:00:00.123456Z"));
    }

    @Test
    void aBalancedCaptureIsAccepted() {
        LedgerEntryPostedV1 e = posted(100, 2, 98, List.of(RECEIVABLE, PAYABLE, FEE));

        assertThat(e.effectiveAt()).isEqualTo(Instant.parse("2026-12-16T10:00:00.123Z"));
        assertThat(e.aggregateId()).isEqualTo(e.paymentId()); // the aggregate is the payment
    }

    @Test
    void netPlusFeeMustBeTheAmount() {
        assertThatThrownBy(() -> posted(100, 2, 97, List.of(RECEIVABLE, PAYABLE, FEE)))
                .hasMessageContaining("net + fee must equal amount");
        assertThatThrownBy(() -> posted(100, -2, 102, List.of(RECEIVABLE, PAYABLE, FEE)))
                .hasMessageContaining("net + fee");
    }

    @Test
    void theLinesMustBalanceAtTheAmount() {
        assertThatThrownBy(() -> posted(100, 2, 98, List.of(RECEIVABLE, PAYABLE)))
                .hasMessageContaining("must balance");
        assertThatThrownBy(() -> posted(100, 0, 100, List.of(RECEIVABLE)))
                .hasMessageContaining("at least 2");
    }

    @Test
    void everyLineIsInTheEntrysCurrency() {
        LedgerLine usd = new LedgerLine("fee_revenue:USD:test", LedgerDirection.CREDIT, 2);
        assertThatThrownBy(() -> posted(100, 2, 98, List.of(RECEIVABLE, PAYABLE, usd)))
                .hasMessageContaining("is not in INR");
    }

    @Test
    void accountsAreCodesNotFreeText() {
        assertThatThrownBy(() -> new LedgerLine("Acme's money", LedgerDirection.DEBIT, 1))
                .hasMessageContaining("account must be");
        assertThatThrownBy(() -> new LedgerLine("fee_revenue:INR:prod", LedgerDirection.DEBIT, 1))
                .hasMessageContaining("account must be");
        assertThatThrownBy(() -> new LedgerLine("fee_revenue:INR:test", LedgerDirection.DEBIT, 0))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
