package com.paystream.ledger.it;

import static com.paystream.ledger.infrastructure.Binary.bytes;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.paystream.common.id.IdPrefix;
import com.paystream.common.id.PublicIds;
import com.paystream.common.id.UuidV7;
import com.paystream.ledger.application.ConflictingFactException;
import com.paystream.ledger.application.LedgerProperties;
import com.paystream.ledger.application.PostingResult;
import com.paystream.ledger.application.PostingService;
import com.paystream.ledger.domain.CaptureFact;
import com.paystream.ledger.domain.JournalEntry;
import com.paystream.ledger.domain.PostingRules;
import com.paystream.test.containers.MySqlContainerConfig;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.ConcurrencyFailureException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.UncategorizedSQLException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

/**
 * Posting against real MySQL: the transaction, duplicates (exit criterion, the idempotency-key
 * half; the inbox half is 8b), conflicts, concurrency, and the books checked by SQL after a random
 * history.
 */
@SpringBootTest
@Import(MySqlContainerConfig.class)
@ActiveProfiles("it")
class PostingIT {

    @Autowired PostingService posting;
    @Autowired LedgerProperties properties;
    @Autowired JdbcTemplate jdbc;
    @Autowired MeterRegistry meters;

    static CaptureFact capture(String merchant, long amount, String currency, boolean live) {
        return new CaptureFact(
                PublicIds.newId(IdPrefix.PAYMENT),
                merchant,
                amount,
                currency,
                live,
                Instant.parse("2026-12-16T10:15:30.123Z"),
                PublicIds.newId(IdPrefix.EVENT));
    }

    JournalEntry entryFor(CaptureFact fact) {
        return PostingRules.capture(UuidV7.next(), fact, properties.fees());
    }

    PostingResult post(CaptureFact fact) {
        return posting.post(entryFor(fact));
    }

    /** What a consumer will do (8b): a transient lock failure is retried, nothing else. */
    PostingResult postRetrying(CaptureFact fact, AtomicInteger retries) {
        while (true) {
            try {
                return post(fact);
            } catch (ConcurrencyFailureException transientFailure) {
                retries.incrementAndGet();
            }
        }
    }

    long payable(String merchant, String currency, boolean live) {
        return jdbc.queryForObject(
                "SELECT b.balance FROM account_balances b JOIN accounts a ON a.id = b.account_id"
                        + " WHERE a.code = ?",
                Long.class,
                "merchant_payable:" + merchant + ":" + currency + ":" + (live ? "live" : "test"));
    }

    int count(String sql, Object... args) {
        return jdbc.queryForObject(sql, Integer.class, args);
    }

    @Test
    void aCaptureBecomesOneEntryWithThreeLinesAndAMerchantBalance() {
        String merchant = PublicIds.newId(IdPrefix.MERCHANT);
        CaptureFact fact = capture(merchant, 125_000, "INR", false);

        assertThat(post(fact)).isEqualTo(PostingResult.POSTED);

        byte[] payment = bytes(PublicIds.decode(IdPrefix.PAYMENT, fact.paymentId()));
        assertThat(
                        jdbc.queryForList(
                                """
                                SELECT a.code, l.direction, l.amount
                                FROM journal_entries e
                                JOIN ledger_lines l ON l.journal_entry_id = e.id
                                JOIN accounts a ON a.id = l.account_id
                                WHERE e.reference_id = ? ORDER BY l.id
                                """,
                                payment))
                .extracting(r -> r.get("code") + " " + r.get("direction") + " " + r.get("amount"))
                .containsExactly(
                        "acquirer_receivable:INR:test DEBIT 125000",
                        "merchant_payable:" + merchant + ":INR:test CREDIT 122500",
                        "fee_revenue:INR:test CREDIT 2500");
        assertThat(payable(merchant, "INR", false)).isEqualTo(122_500);
        assertThat(
                        jdbc.queryForObject(
                                        "SELECT effective_at FROM journal_entries WHERE"
                                                + " reference_id = ?",
                                        java.sql.Timestamp.class,
                                        payment)
                                .toInstant())
                .isEqualTo(fact.capturedAt()); // when the money moved, not when we booked it
    }

    @Test
    void theSameCaptureFromAnotherEventIsBookedOnce() {
        String merchant = PublicIds.newId(IdPrefix.MERCHANT);
        CaptureFact fact = capture(merchant, 50_000, "INR", false);
        CaptureFact republished =
                new CaptureFact(
                        fact.paymentId(),
                        merchant,
                        50_000,
                        "INR",
                        false,
                        fact.capturedAt(),
                        PublicIds.newId(IdPrefix.EVENT)); // new event, same business fact
        double before = duplicates();

        assertThat(post(fact)).isEqualTo(PostingResult.POSTED);
        assertThat(post(republished)).isEqualTo(PostingResult.DUPLICATE);
        assertThat(post(fact)).isEqualTo(PostingResult.DUPLICATE);

        assertThat(
                        count(
                                "SELECT COUNT(*) FROM journal_entries WHERE reference_id = ?",
                                bytes(PublicIds.decode(IdPrefix.PAYMENT, fact.paymentId()))))
                .isEqualTo(1);
        assertThat(payable(merchant, "INR", false)).isEqualTo(49_000);
        assertThat(duplicates()).isEqualTo(before + 2);
    }

    double duplicates() {
        return meters.counter("paystream.ledger.entries.duplicate", "reason", "idempotency_key")
                .count();
    }

    @Test
    void theSameCaptureWithAnotherAmountIsAConflictNotAReplay() {
        String merchant = PublicIds.newId(IdPrefix.MERCHANT);
        CaptureFact fact = capture(merchant, 50_000, "INR", false);
        post(fact);
        CaptureFact changed =
                new CaptureFact(
                        fact.paymentId(),
                        merchant,
                        60_000,
                        "INR",
                        false,
                        fact.capturedAt(),
                        PublicIds.newId(IdPrefix.EVENT));

        assertThatThrownBy(() -> post(changed))
                .isInstanceOf(ConflictingFactException.class)
                .hasMessageContaining("payment_capture:" + fact.paymentId());
        assertThat(payable(merchant, "INR", false)).isEqualTo(49_000);
    }

    @Test
    void testAndLiveMoneyLandInDifferentAccounts() {
        String merchant = PublicIds.newId(IdPrefix.MERCHANT);

        post(capture(merchant, 10_000, "USD", false));
        post(capture(merchant, 30_000, "USD", true));

        assertThat(payable(merchant, "USD", false)).isEqualTo(9_800);
        assertThat(payable(merchant, "USD", true)).isEqualTo(29_400);
    }

    /**
     * F8-h and F8-i at once: 40 captures of one merchant on 8 threads, in a currency nobody used
     * yet, so the first ones also race to open the same three accounts.
     */
    @Test
    void concurrentCapturesOfOneMerchantAddUpExactly() throws Exception {
        String merchant = PublicIds.newId(IdPrefix.MERCHANT);
        String currency = "GBP";
        AtomicInteger retries = new AtomicInteger();
        List<Callable<PostingResult>> work = new ArrayList<>();
        long expected = 0;
        for (int i = 1; i <= 40; i++) {
            CaptureFact fact = capture(merchant, 1_000L * i, currency, true);
            expected += fact.amountCaptured() - properties.fees().feeOn(fact.amountCaptured());
            work.add(() -> postRetrying(fact, retries));
        }

        List<PostingResult> results = new ArrayList<>();
        try (ExecutorService pool = Executors.newFixedThreadPool(8)) {
            for (Future<PostingResult> f : pool.invokeAll(work)) {
                results.add(f.get());
            }
        }

        assertThat(results).containsOnly(PostingResult.POSTED).hasSize(40);
        assertThat(payable(merchant, currency, true)).isEqualTo(expected);
        assertThat(
                        count(
                                "SELECT version FROM account_balances b JOIN accounts a"
                                        + " ON a.id = b.account_id WHERE a.code = ?",
                                "merchant_payable:" + merchant + ":GBP:live"))
                .isEqualTo(40);
        assertThat(count("SELECT COUNT(*) FROM accounts WHERE code LIKE '%:GBP:live'"))
                .isEqualTo(3); // each account opened exactly once
        System.out.println("concurrent postings: transient lock failures retried = " + retries);
    }

    /**
     * The exit criterion again, this time through the database: a random history (seeded, so a
     * failure reproduces) and then the books checked with SQL, the way the invariant checker (8c)
     * will.
     */
    @Test
    void aRandomHistoryLeavesTheBooksBalancedInTheDatabase() {
        Random random = new Random(20261216);
        List<String> merchants =
                List.of(
                        PublicIds.newId(IdPrefix.MERCHANT),
                        PublicIds.newId(IdPrefix.MERCHANT),
                        PublicIds.newId(IdPrefix.MERCHANT));
        List<String> currencies = List.of("INR", "USD", "EUR", "JPY");
        for (int i = 0; i < 200; i++) {
            post(
                    capture(
                            merchants.get(random.nextInt(merchants.size())),
                            1 + random.nextLong(10_000_000),
                            currencies.get(random.nextInt(currencies.size())),
                            random.nextBoolean()));
        }

        assertThat(
                        jdbc.queryForList(
                                """
                                SELECT journal_entry_id FROM ledger_lines GROUP BY journal_entry_id
                                HAVING SUM(CASE direction WHEN 'DEBIT' THEN amount ELSE -amount END) <> 0
                                    OR COUNT(*) < 2
                                """))
                .as("unbalanced entries")
                .isEmpty();
        assertThat(
                        jdbc.queryForList(
                                """
                                SELECT a.currency, a.livemode FROM ledger_lines l
                                JOIN accounts a ON a.id = l.account_id
                                GROUP BY a.currency, a.livemode
                                HAVING SUM(CASE l.direction WHEN 'DEBIT' THEN l.amount ELSE -l.amount END) <> 0
                                """))
                .as("trial balance per currency and mode")
                .isEmpty();
        assertThat(
                        jdbc.queryForList(
                                """
                                SELECT a.code FROM account_balances b JOIN accounts a ON a.id = b.account_id
                                WHERE b.balance <> (
                                  SELECT COALESCE(SUM(CASE WHEN l.direction = a.normal_balance
                                                           THEN l.amount ELSE -l.amount END), 0)
                                  FROM ledger_lines l WHERE l.account_id = a.id)
                                """))
                .as("running balances that drifted from their lines")
                .isEmpty();
        assertThat(
                        count(
                                "SELECT COUNT(*) FROM account_balances b JOIN accounts a ON a.id ="
                                        + " b.account_id WHERE a.owner_type = 'PLATFORM'"))
                .as("platform accounts keep no running balance")
                .isZero();
    }

    @Test
    void theDatabaseRefusesWhatTheDomainRefuses() {
        post(capture(PublicIds.newId(IdPrefix.MERCHANT), 1_000, "EUR", false));
        byte[] entry = jdbc.queryForObject("SELECT id FROM journal_entries LIMIT 1", byte[].class);
        byte[] account = jdbc.queryForObject("SELECT id FROM accounts LIMIT 1", byte[].class);
        String insert =
                "INSERT INTO ledger_lines (journal_entry_id, account_id, direction, amount,"
                        + " currency, created_at) VALUES (?, ?, ?, ?, 'EUR', NOW(6))";

        // MySQL error 3819 (check constraint violated) is not translated by Spring: it arrives as
        // an UncategorizedSQLException. Fine for the consumer (8b), which retries only an
        // allow-list of transient errors and dead-letters everything else, this included.
        assertThatThrownBy(() -> jdbc.update(insert, entry, account, "DEBIT", 0))
                .isInstanceOf(UncategorizedSQLException.class)
                .hasMessageContaining("ck_lines_amount");
        assertThatThrownBy(() -> jdbc.update(insert, entry, account, "UPWARD", 5))
                .isInstanceOf(UncategorizedSQLException.class)
                .hasMessageContaining("ck_lines_direction");
        assertThatThrownBy(() ->
                        jdbc.update(insert, entry, bytes(UuidV7.next()), "DEBIT", 5)) // no account
                .isInstanceOf(DataIntegrityViolationException.class);
    }
}
