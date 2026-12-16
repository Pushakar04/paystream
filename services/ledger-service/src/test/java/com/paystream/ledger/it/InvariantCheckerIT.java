package com.paystream.ledger.it;

import static org.assertj.core.api.Assertions.assertThat;

import com.paystream.common.id.IdPrefix;
import com.paystream.common.id.PublicIds;
import com.paystream.common.id.UuidV7;
import com.paystream.ledger.application.InvariantChecker;
import com.paystream.ledger.application.InvariantChecker.Report;
import com.paystream.ledger.support.AbstractLedgerIT;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/**
 * The checker against real corruption (design §2.10). The test's database user can do what {@code
 * ledger_app} can't (UPDATE a balance, write a one-sided entry), which is exactly the kind of
 * "something got around the domain" the checker exists for. Each test removes its damage again, so
 * the shared database stays clean for the other ITs.
 */
class InvariantCheckerIT extends AbstractLedgerIT {

    @Autowired InvariantChecker checker;
    @Autowired MeterRegistry meters;

    @Test
    void aLedgerBuiltByTheServiceIsClean() {
        String merchant = PublicIds.newId(IdPrefix.MERCHANT);
        String payment = PublicIds.newId(IdPrefix.PAYMENT);
        publish(captured(merchant, payment, 125_000));
        await("booked", () -> entriesFor(payment) == 1);

        Report report = checker.check();

        assertThat(report.clean()).as(report.toString()).isTrue();
        assertThat(gauge("paystream.ledger.unbalanced_entries")).isZero();
        assertThat(gauge("paystream.ledger.trial_balance_mismatches")).isZero();
        assertThat(gauge("paystream.ledger.balance_drift_accounts")).isZero();
    }

    @Test
    void oneSidedAndEmptyEntriesAreUnbalancedAndBreakTheTrialBalanceOfTheirBook() {
        UUID account = UuidV7.next();
        UUID entry = UuidV7.next();
        UUID empty = UuidV7.next(); // a header with no lines: SUM() is NULL there, not 0
        jdbc.update(
                "INSERT INTO accounts (id, code, account_type, owner_type, owner_id, currency,"
                    + " livemode, normal_balance, created_at) VALUES (?,"
                    + " 'acquirer_receivable:ZZZ:test', 'ACQUIRER_RECEIVABLE', 'PLATFORM', NULL,"
                    + " 'ZZZ', FALSE, 'DEBIT', NOW(6))",
                bytes(account));
        for (UUID id : new UUID[] {entry, empty}) {
            jdbc.update(
                    "INSERT INTO journal_entries (id, entry_type, reference_type, reference_id,"
                        + " merchant_id, idempotency_key, source_event_id, currency, livemode,"
                        + " description, effective_at, created_at) VALUES (?, 'PAYMENT_CAPTURE',"
                        + " 'PAYMENT', ?, ?, ?, ?, 'ZZZ', FALSE, 'manual insert', NOW(6), NOW(6))",
                    bytes(id),
                    bytes(UuidV7.next()),
                    bytes(UuidV7.next()),
                    "manual:" + id,
                    bytes(UuidV7.next()));
        }
        jdbc.update(
                "INSERT INTO ledger_lines (journal_entry_id, account_id, direction, amount,"
                        + " currency, created_at) VALUES (?, ?, 'DEBIT', 7, 'ZZZ', NOW(6))",
                bytes(entry),
                bytes(account));
        try {
            Report report = checker.check();

            assertThat(report.unbalancedEntries()) // Σ = +7; no lines at all
                    .containsExactlyInAnyOrder(hex(entry), hex(empty));
            assertThat(report.trialBalanceMismatches()).containsExactly("ZZZ:test");
            assertThat(report.balanceDrift())
                    .isEmpty(); // platform accounts have no running balance
            assertThat(gauge("paystream.ledger.unbalanced_entries")).isEqualTo(2);
            assertThat(gauge("paystream.ledger.trial_balance_mismatches")).isEqualTo(1);
        } finally {
            jdbc.update("DELETE FROM ledger_lines WHERE journal_entry_id = ?", bytes(entry));
            jdbc.update(
                    "DELETE FROM journal_entries WHERE id IN (?, ?)", bytes(entry), bytes(empty));
            jdbc.update("DELETE FROM accounts WHERE id = ?", bytes(account));
        }
        assertThat(checker.check().clean()).isTrue(); // and the gauges go back to 0
        assertThat(gauge("paystream.ledger.unbalanced_entries")).isZero();
    }

    @Test
    void aRunningBalanceEditedBehindTheLedgersBackIsDrift() {
        String merchant = PublicIds.newId(IdPrefix.MERCHANT);
        String payment = PublicIds.newId(IdPrefix.PAYMENT);
        publish(captured(merchant, payment, 50_000));
        await("booked", () -> entriesFor(payment) == 1);
        String code = "merchant_payable:" + merchant + ":INR:test";
        String bump =
                "UPDATE account_balances SET balance = balance + ? WHERE account_id ="
                        + " (SELECT id FROM accounts WHERE code = ?)";

        jdbc.update(bump, 1, code); // one paisa nobody can explain
        try {
            Report report = checker.check();

            assertThat(report.balanceDrift()).containsExactly(code);
            assertThat(report.unbalancedEntries()).isEmpty(); // the journal itself is fine
            assertThat(report.trialBalanceMismatches()).isEmpty();
            assertThat(gauge("paystream.ledger.balance_drift_accounts")).isEqualTo(1);
        } finally {
            jdbc.update(bump, -1, code);
        }
        assertThat(checker.check().clean()).isTrue();
    }

    private double gauge(String name) {
        return meters.get(name).gauge().value();
    }

    private static String hex(UUID id) {
        return java.util.HexFormat.of().withUpperCase().formatHex(bytes(id));
    }
}
