package com.paystream.ledger.domain;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Business facts → journal entries (design §2.3). A pure function: no database, no clock, so every
 * case is a millisecond unit test and a property test can try thousands.
 *
 * <p>A capture of ₹1,250 at 2%:
 *
 * <pre>
 * Dr acquirer_receivable:INR:test           125,000
 *    Cr merchant_payable:mer_A:INR:test               122,500
 *    Cr fee_revenue:INR:test                            2,500
 * </pre>
 *
 * A line whose amount would be 0 is left out (amounts are always > 0): a fee that rounds to 0 gives
 * a 2-line entry, and so does a 100% fee (nothing for the merchant).
 */
public final class PostingRules {

    /** The business fact behind a capture: one capture per payment (P7-12, design §2.11). */
    public static String captureKey(String paymentId) {
        return "payment_capture:" + paymentId;
    }

    public static JournalEntry capture(UUID entryId, CaptureFact fact, FeeSchedule fees) {
        if (fact.amountCaptured() <= 0) {
            throw new LedgerViolation("captured amount must be > 0, was " + fact.amountCaptured());
        }
        long fee = fees.feeOn(fact.amountCaptured());
        long net = fact.amountCaptured() - fee;
        String currency = fact.currency();
        boolean live = fact.livemode();

        List<Line> lines = new ArrayList<>(3);
        lines.add(
                Line.debit(
                        AccountKey.platform(AccountType.ACQUIRER_RECEIVABLE, currency, live),
                        fact.amountCaptured()));
        if (net > 0) {
            lines.add(
                    Line.credit(
                            AccountKey.merchant(
                                    AccountType.MERCHANT_PAYABLE,
                                    fact.merchantId(),
                                    currency,
                                    live),
                            net));
        }
        if (fee > 0) {
            lines.add(
                    Line.credit(AccountKey.platform(AccountType.FEE_REVENUE, currency, live), fee));
        }
        return new JournalEntry(
                entryId,
                EntryType.PAYMENT_CAPTURE,
                fact.paymentId(),
                fact.merchantId(),
                captureKey(fact.paymentId()),
                fact.sourceEventId(),
                currency,
                live,
                "capture " + fact.paymentId() + " fee " + fees.rateBps() + " bps",
                fact.capturedAt(),
                lines);
    }

    private PostingRules() {}
}
