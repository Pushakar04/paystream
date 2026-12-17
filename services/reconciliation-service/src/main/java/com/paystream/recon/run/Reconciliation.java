package com.paystream.recon.run;

import com.paystream.recon.ingest.Ingestor;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.Optional;
import org.springframework.stereotype.Service;

/** The two things operators and the schedule do: take new files and run, or run again. */
@Service
public class Reconciliation {

    private final Ingestor ingestor;
    private final ReconciliationRun runs;
    private final ReconMetrics metrics;
    private final MeterRegistry meters;

    public Reconciliation(
            Ingestor ingestor, ReconciliationRun runs, ReconMetrics metrics, MeterRegistry meters) {
        this.ingestor = ingestor;
        this.runs = runs;
        this.metrics = metrics;
        this.meters = meters;
    }

    /** Ingest what's new; run if anything was. */
    public Optional<RunSummary> ingestAndRun() {
        Ingestor.Outcome outcome = ingestor.ingestNew();
        return outcome.ingested() > 0 ? Optional.of(run(ReconciliationRun.FILE)) : Optional.empty();
    }

    /** Ingest what's new, then run whatever happened (the operator's button). */
    public RunSummary rescan() {
        ingestor.ingestNew();
        return run(ReconciliationRun.RESCAN);
    }

    private RunSummary run(String trigger) {
        RunSummary summary = runs.run(trigger);
        metrics.refresh();
        if (summary.run() > 0) {
            meters.counter("paystream.recon.runs", "trigger", trigger).increment();
        }
        return summary;
    }
}
