package com.paystream.ledger.infrastructure;

import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * The invariant checks (design §2.10) as SQL. Read-only: {@code ledger_app}'s SELECT is enough.
 * Each returns the offenders (capped, for the log), so a mismatch points at the rows to look at.
 *
 * <p>Full scans. Fine at portfolio scale; a large ledger would check incrementally from a watermark
 * (§12.4, §14.4).
 */
@Repository
public class InvariantQueries {

    static final int SAMPLE = 20;

    /** debit as +, credit as − */
    private static final String SIGNED =
            "CASE l.direction WHEN 'DEBIT' THEN l.amount ELSE -l.amount END";

    private final JdbcTemplate jdbc;

    public InvariantQueries(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** Entries whose lines don't sum to zero, or with fewer than 2 lines (as hex ids). */
    public List<String> unbalancedEntries() {
        return jdbc.queryForList(
                """
                SELECT HEX(e.id)
                  FROM journal_entries e
                  LEFT JOIN ledger_lines l ON l.journal_entry_id = e.id
                 GROUP BY e.id
                HAVING COUNT(l.id) < 2 OR SUM(%s) <> 0
                 LIMIT %d
                """
                        .formatted(SIGNED, SAMPLE),
                String.class);
    }

    /** (currency, mode) books whose debits and credits differ, as {@code "INR:test"}. */
    public List<String> trialBalanceMismatches() {
        return jdbc.queryForList(
                """
                SELECT CONCAT(l.currency, ':', IF(a.livemode, 'live', 'test'))
                  FROM ledger_lines l
                  JOIN accounts a ON a.id = l.account_id
                 GROUP BY l.currency, a.livemode
                HAVING SUM(%s) <> 0
                 LIMIT %d
                """
                        .formatted(SIGNED, SAMPLE),
                String.class);
    }

    /** Accounts whose running balance isn't the signed sum of their lines (as account codes). */
    public List<String> balanceDrift() {
        return jdbc.queryForList(
                """
                SELECT a.code
                  FROM accounts a
                  JOIN account_balances b ON b.account_id = a.id
                  LEFT JOIN ledger_lines l ON l.account_id = a.id
                 GROUP BY a.id, a.code, a.normal_balance, b.balance
                HAVING b.balance <> COALESCE(SUM(
                         CASE WHEN l.direction = a.normal_balance THEN l.amount ELSE -l.amount END), 0)
                 LIMIT %d
                """
                        .formatted(SAMPLE),
                String.class);
    }
}
