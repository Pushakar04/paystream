package com.paystream.ledger.application;

import com.paystream.ledger.infrastructure.InvariantQueries;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Trust, but check (design §2.10). The domain can't build an unbalanced entry; this looks for
 * evidence that something got around it anyway: a bug, a manual SQL insert, a bad restore.
 *
 * <p>All three checks run in <b>one read-only REPEATABLE READ transaction</b>, so they see one
 * consistent snapshot. Without it a capture committed between the lines query and the balance query
 * would look like drift: a false page at 3 a.m.
 *
 * <p>Results are gauges (alert when &gt; 0, blueprint: page immediately) and an ERROR log naming
 * the offenders. The gauges hold the last completed run; a run that fails (database down) leaves
 * them as they were and counts {@code paystream.ledger.invariants.errors}.
 */
@Service
public class InvariantChecker {

    private static final Logger log = LoggerFactory.getLogger(InvariantChecker.class);

    /** One run's findings; the lists are samples (at most 20 each). */
    public record Report(
            List<String> unbalancedEntries,
            List<String> trialBalanceMismatches,
            List<String> balanceDrift) {

        public boolean clean() {
            return unbalancedEntries.isEmpty()
                    && trialBalanceMismatches.isEmpty()
                    && balanceDrift.isEmpty();
        }
    }

    private final InvariantQueries queries;
    private final AtomicLong unbalanced = new AtomicLong();
    private final AtomicLong trialBalance = new AtomicLong();
    private final AtomicLong drift = new AtomicLong();

    public InvariantChecker(InvariantQueries queries, MeterRegistry meters) {
        this.queries = queries;
        Gauge.builder("paystream.ledger.unbalanced_entries", unbalanced, AtomicLong::get)
                .description("Journal entries whose lines don't balance (should be 0)")
                .register(meters);
        Gauge.builder("paystream.ledger.trial_balance_mismatches", trialBalance, AtomicLong::get)
                .description("(currency, mode) books where debits != credits (should be 0)")
                .register(meters);
        Gauge.builder("paystream.ledger.balance_drift_accounts", drift, AtomicLong::get)
                .description("Running balances that differ from their lines (should be 0)")
                .register(meters);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Report check() {
        Report report =
                new Report(
                        queries.unbalancedEntries(),
                        queries.trialBalanceMismatches(),
                        queries.balanceDrift());
        unbalanced.set(report.unbalancedEntries().size());
        trialBalance.set(report.trialBalanceMismatches().size());
        drift.set(report.balanceDrift().size());
        if (!report.clean()) {
            log.error(
                    "Ledger invariants violated: unbalanced entries {}, trial balance {}, drifted"
                            + " balances {}",
                    report.unbalancedEntries(),
                    report.trialBalanceMismatches(),
                    report.balanceDrift());
        }
        return report;
    }
}
