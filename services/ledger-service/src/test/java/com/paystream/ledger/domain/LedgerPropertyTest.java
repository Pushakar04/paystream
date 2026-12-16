package com.paystream.ledger.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.paystream.common.id.IdPrefix;
import com.paystream.common.id.PublicIds;
import com.paystream.common.id.UuidV7;
import java.math.BigInteger;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import net.jqwik.api.Arbitraries;
import net.jqwik.api.Arbitrary;
import net.jqwik.api.Combinators;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.Provide;
import net.jqwik.api.constraints.IntRange;
import net.jqwik.api.constraints.LongRange;

/**
 * Exit criterion of Phase 8 (blueprint §19.2): <b>random postings always balance</b>.
 *
 * <p>jqwik generates the inputs and, when a property fails, <b>shrinks</b> the counter-example to
 * the smallest one it can find (amount 1, not amount 7,318,004,112), so the failure explains
 * itself. Each property runs 1,000 tries by default.
 */
class LedgerPropertyTest {

    /** JavaScript-safe integer (2^53 - 1): the event contracts' upper bound for amounts. */
    static final long MAX_AMOUNT = 9_007_199_254_740_991L;

    static final List<String> MERCHANTS =
            List.of(
                    PublicIds.newId(IdPrefix.MERCHANT),
                    PublicIds.newId(IdPrefix.MERCHANT),
                    PublicIds.newId(IdPrefix.MERCHANT));

    @Provide
    Arbitrary<CaptureFact> captures() {
        return Combinators.combine(
                        Arbitraries.of(MERCHANTS),
                        Arbitraries.longs().between(1, MAX_AMOUNT).edgeCases(e -> e.add(1L)),
                        Arbitraries.of("INR", "USD", "EUR", "GBP", "JPY"),
                        Arbitraries.of(true, false))
                .as((merchant, amount, currency, live) ->
                        new CaptureFact(
                                PublicIds.newId(IdPrefix.PAYMENT),
                                merchant,
                                amount,
                                currency,
                                live,
                                Instant.parse("2026-12-16T10:00:00Z"),
                                PublicIds.newId(IdPrefix.EVENT)));
    }

    @Provide
    Arbitrary<List<CaptureFact>> histories() {
        return captures().list().ofMinSize(1).ofMaxSize(200);
    }

    /** Any capture, at any fee rate, gives a well-formed entry that moves exactly the amount. */
    @Property
    void everyCaptureEntryBalances(
            @ForAll("captures") CaptureFact fact,
            @ForAll @IntRange(min = 0, max = 10_000) int bps) {
        FeeSchedule fees = new FeeSchedule(bps);
        JournalEntry e = PostingRules.capture(UuidV7.next(), fact, fees);

        long debits = sum(e, Direction.DEBIT);
        long credits = sum(e, Direction.CREDIT);
        long fee = fees.feeOn(fact.amountCaptured());
        long net = fact.amountCaptured() - fee;

        assertThat(debits).isEqualTo(credits).isEqualTo(fact.amountCaptured());
        assertThat(e.lines()).allSatisfy(l -> assertThat(l.amount()).isPositive());
        assertThat(fee).isBetween(0L, fact.amountCaptured());
        assertThat(e.lines()).hasSize(2 + (fee > 0 ? 1 : 0) + (net > 0 ? 1 : 0) - 1);
        assertThat(e.runningBalanceChanges().values().stream().mapToLong(Long::longValue).sum())
                .isEqualTo(net); // what the merchant is owed = captured - fee
    }

    /** The fee is the exact value rounded half up: never more than half a minor unit off. */
    @Property
    void theFeeIsCorrectlyRounded(
            @ForAll @LongRange(min = 0, max = MAX_AMOUNT) long amount,
            @ForAll @IntRange(min = 0, max = 10_000) int bps) {
        BigInteger exactTimes10k = BigInteger.valueOf(amount).multiply(BigInteger.valueOf(bps));
        BigInteger feeTimes10k =
                BigInteger.valueOf(new FeeSchedule(bps).feeOn(amount))
                        .multiply(BigInteger.valueOf(10_000));
        BigInteger error = feeTimes10k.subtract(exactTimes10k); // in 1/10,000 of a minor unit

        assertThat(error).isBetween(BigInteger.valueOf(-4_999), BigInteger.valueOf(5_000));
    }

    @Property
    void aBiggerAmountNeverHasASmallerFee(
            @ForAll @LongRange(min = 0, max = MAX_AMOUNT - 1) long amount,
            @ForAll @LongRange(min = 1, max = 1_000_000) long more,
            @ForAll @IntRange(min = 0, max = 10_000) int bps) {
        FeeSchedule fees = new FeeSchedule(bps);
        assertThat(fees.feeOn(Math.min(MAX_AMOUNT, amount + more)))
                .isGreaterThanOrEqualTo(fees.feeOn(amount));
    }

    /**
     * Book a random history of captures and check the books as a whole, per (currency, mode):
     *
     * <ul>
     *   <li><b>trial balance</b>: Σ debits = Σ credits over all lines;
     *   <li><b>accounting equation</b>: assets = liabilities + revenue, i.e. receivable = Σ
     *       merchant payables + fee revenue;
     *   <li>each merchant's <b>running balance</b> (built from {@code runningBalanceChanges}, as
     *       the database row will be) equals the signed sum of that account's lines.
     * </ul>
     */
    @Property(tries = 300)
    void aRandomHistoryOfPostingsKeepsTheBooksBalanced(
            @ForAll("histories") List<CaptureFact> history,
            @ForAll @IntRange(min = 0, max = 10_000) int bps) {
        FeeSchedule fees = new FeeSchedule(bps);
        Map<String, BigInteger> debitsPerBook = new HashMap<>();
        Map<String, BigInteger> creditsPerBook = new HashMap<>();
        Map<AccountKey, BigInteger> fromLines = new HashMap<>();
        Map<AccountKey, BigInteger> running = new HashMap<>();

        for (CaptureFact fact : history) {
            JournalEntry e = PostingRules.capture(UuidV7.next(), fact, fees);
            String book = e.currency() + ":" + e.livemode();
            for (Line l : e.lines()) {
                BigInteger amount = BigInteger.valueOf(l.amount());
                (l.direction() == Direction.DEBIT ? debitsPerBook : creditsPerBook)
                        .merge(book, amount, BigInteger::add);
                fromLines.merge(
                        l.account(), BigInteger.valueOf(l.balanceEffect()), BigInteger::add);
            }
            e.runningBalanceChanges()
                    .forEach((k, v) -> running.merge(k, BigInteger.valueOf(v), BigInteger::add));
        }

        assertThat(debitsPerBook).isEqualTo(creditsPerBook);
        Map<String, BigInteger> assets = new HashMap<>();
        Map<String, BigInteger> liabilitiesAndRevenue = new HashMap<>();
        fromLines.forEach((account, balance) ->
                (account.type() == AccountType.ACQUIRER_RECEIVABLE ? assets : liabilitiesAndRevenue)
                        .merge(
                                account.currency() + ":" + account.livemode(),
                                balance,
                                BigInteger::add));
        assertThat(assets).isEqualTo(liabilitiesAndRevenue);
        running.forEach(
                (account, balance) -> assertThat(fromLines.get(account)).isEqualTo(balance));
        assertThat(fromLines.keySet().stream().filter(a -> a.type().keepsRunningBalance()))
                .allSatisfy(a -> assertThat(running).containsKey(a));
    }

    @Provide
    Arbitrary<List<Line>> anyLines() {
        Arbitrary<AccountKey> accounts =
                Arbitraries.of(
                        AccountKey.platform(AccountType.ACQUIRER_RECEIVABLE, "INR", false),
                        AccountKey.platform(AccountType.FEE_REVENUE, "INR", false),
                        AccountKey.merchant(
                                AccountType.MERCHANT_PAYABLE, MERCHANTS.get(0), "INR", false));
        Arbitrary<Line> line =
                Combinators.combine(
                                accounts,
                                Arbitraries.of(Direction.class),
                                Arbitraries.longs().between(1, 20))
                        .as(Line::new);
        return line.list().ofMinSize(0).ofMaxSize(6);
    }

    /**
     * The other direction: the constructor accepts <b>exactly</b> the balanced sets of 2+ lines.
     * Small amounts (1-20) make balanced sets common enough to be tried often.
     */
    @Property(tries = 3_000)
    void anEntryCanBeBuiltIfAndOnlyIfItBalances(@ForAll("anyLines") List<Line> lines) {
        boolean balanced =
                lines.size() >= 2
                        && lines.stream()
                                        .mapToLong(l ->
                                                l.direction() == Direction.DEBIT
                                                        ? l.amount()
                                                        : -l.amount())
                                        .sum()
                                == 0;
        if (balanced) {
            assertThat(entry(lines).lines()).isEqualTo(lines);
        } else {
            assertThatThrownBy(() -> entry(lines)).isInstanceOf(LedgerViolation.class);
        }
    }

    static JournalEntry entry(List<Line> lines) {
        return new JournalEntry(
                UuidV7.next(),
                EntryType.PAYMENT_CAPTURE,
                PublicIds.newId(IdPrefix.PAYMENT),
                MERCHANTS.get(0),
                "payment_capture:any",
                PublicIds.newId(IdPrefix.EVENT),
                "INR",
                false,
                "any",
                Instant.now(),
                lines);
    }

    static long sum(JournalEntry e, Direction d) {
        return e.lines().stream()
                .filter(l -> l.direction() == d)
                .mapToLong(Line::amount)
                .reduce(0, Math::addExact);
    }
}
