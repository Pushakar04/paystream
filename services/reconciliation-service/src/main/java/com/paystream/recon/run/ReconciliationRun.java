package com.paystream.recon.run;

import com.paystream.events.EventEnvelope;
import com.paystream.outbox.OutboxWriter;
import com.paystream.recon.ingest.FileStore;
import com.paystream.recon.matching.Finding;
import com.paystream.recon.matching.MatchResult;
import com.paystream.recon.matching.Matcher;
import com.paystream.recon.matching.Snapshot;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.util.HashSet;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * One reconciliation run, in one transaction (phase-09 §2.9): lock, snapshot, match, then record
 * resolutions and announce them ({@code outcome_resolved}), open new discrepancies (each announced
 * once through the outbox), keep the ones still found, close the ones no longer found. Runs never
 * overlap: the lock row serializes them.
 */
@Service
public class ReconciliationRun {

    private static final Logger log = LoggerFactory.getLogger(ReconciliationRun.class);

    public static final String FILE = "FILE";
    public static final String RESCAN = "RESCAN";

    private final RunStore store;
    private final FileStore files;
    private final OutboxWriter outbox;
    private final Clock clock;
    private final MeterRegistry meters;

    public ReconciliationRun(
            RunStore store,
            FileStore files,
            OutboxWriter outbox,
            Clock clock,
            MeterRegistry meters) {
        this.store = store;
        this.files = files;
        this.outbox = outbox;
        this.clock = clock;
        this.meters = meters;
    }

    @Transactional
    public RunSummary run(String trigger) {
        store.lock();
        Optional<LocalDate[]> range = files.range();
        if (range.isEmpty()) {
            return RunSummary.none(trigger); // nothing from the bank yet: nothing to compare
        }
        Instant now = clock.instant();
        Snapshot snapshot = store.snapshot(range.get()[0], range.get()[1]);
        MatchResult result = Matcher.match(snapshot);
        long run = store.startRun(trigger, range.get()[1], now);
        String correlation = "recon_run_" + run;

        store.insertResolutions(result.resolutions(), run, now);
        int announced = announceResolutions(correlation, now);

        Map<String, RunStore.Existing> existing = store.discrepancies();
        Set<String> found = new HashSet<>();
        int opened = 0;
        for (Finding f : result.findings()) {
            String key = RunStore.key(f.kind(), f.requestId());
            found.add(key);
            RunStore.Existing e = existing.get(key);
            if (e == null) {
                store.open(f, run, now);
            } else {
                store.seen(e.id(), f, run, now, !e.open());
            }
            if (e == null || !e.open()) {
                opened++;
                announce(f, correlation, now);
            }
        }
        int closed = 0;
        for (Map.Entry<String, RunStore.Existing> e : existing.entrySet()) {
            if (e.getValue().open() && !found.contains(e.getKey())) {
                store.resolve(e.getValue().id(), run, now);
                closed++;
            }
        }
        int openAfter = result.findings().size();
        RunSummary summary =
                new RunSummary(
                        run,
                        trigger,
                        range.get()[1],
                        result.matched(),
                        result.awaiting(),
                        result.resolutions().size(),
                        opened,
                        closed,
                        openAfter,
                        announced);
        store.finishRun(run, summary, clock.instant());
        log.info(
                "Reconciliation run {} ({}, files up to {}): {} matched, {} awaiting, {} resolved"
                        + " ({} announced), {} discrepancies open ({} new, {} closed)",
                run,
                trigger,
                summary.upTo(),
                summary.matched(),
                summary.awaiting(),
                summary.resolved(),
                summary.announced(),
                summary.openAfter(),
                summary.opened(),
                summary.closed());
        return summary;
    }

    /**
     * Writes {@code outcome_resolved} for every resolution not announced yet: this run's, and any
     * an earlier run couldn't announce (its payment's owner wasn't known yet). One that can't be
     * built from the file is logged, counted and left for a person; it never fails the run.
     */
    private int announceResolutions(String correlation, Instant now) {
        int announced = 0;
        for (RunStore.PendingResolution r : store.pendingResolutions()) {
            if (r.owner() == null) {
                log.warn("Resolution of {} waits: its merchant is unknown", r.requestId());
                continue;
            }
            EventEnvelope event;
            try {
                event = ResolutionEvents.resolved(r, correlation, now);
            } catch (IllegalArgumentException e) {
                meters.counter("paystream.recon.resolutions.unannounceable").increment();
                log.error("Resolution of {} can't be announced: {}", r.requestId(), e.getMessage());
                continue;
            }
            outbox.append(event);
            store.resolutionAnnounced(r.requestId(), now);
            announced++;
            log.info(
                    "Resolved {}: {} (from the file of {})",
                    r.requestId(),
                    r.outcome(),
                    r.businessDate());
        }
        return announced;
    }

    private void announce(Finding f, String correlation, Instant now) {
        log.warn(
                "Discrepancy {} on {} (business date {}): bank amount {}, ours {}",
                f.kind(),
                f.requestId(),
                f.businessDate(),
                f.bankAmount(),
                f.ourAmount());
        Optional<RunStore.Owner> owner = store.owner(f.paymentId());
        if (owner.isEmpty()) {
            // no event of ours ever named this payment: the row and the gauge still report it
            log.warn("Discrepancy on {} not announced: its merchant is unknown", f.requestId());
            return;
        }
        outbox.append(DiscrepancyEvents.detected(f, owner.get(), correlation, now));
    }
}
