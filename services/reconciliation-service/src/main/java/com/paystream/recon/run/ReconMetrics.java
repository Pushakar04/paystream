package com.paystream.recon.run;

import com.paystream.events.reconciliation.DiscrepancyKind;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tag;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/**
 * {@code paystream.recon.discrepancies.open{kind}}: one gauge per kind, from the table, refreshed
 * at startup and after every run (a restarted instance reports what is open, not zero).
 */
@Component
public class ReconMetrics {

    private final RunStore store;
    private final Map<DiscrepancyKind, AtomicInteger> open = new EnumMap<>(DiscrepancyKind.class);

    public ReconMetrics(RunStore store, MeterRegistry meters) {
        this.store = store;
        for (DiscrepancyKind kind : DiscrepancyKind.values()) {
            if (kind != DiscrepancyKind.UNKNOWN) {
                AtomicInteger value = new AtomicInteger();
                open.put(kind, value);
                meters.gauge(
                        "paystream.recon.discrepancies.open",
                        List.of(Tag.of("kind", kind.name())),
                        value);
            }
        }
    }

    @EventListener(ApplicationReadyEvent.class)
    public void refresh() {
        Map<DiscrepancyKind, Integer> counts = store.openByKind();
        open.forEach((kind, value) -> value.set(counts.getOrDefault(kind, 0)));
    }
}
