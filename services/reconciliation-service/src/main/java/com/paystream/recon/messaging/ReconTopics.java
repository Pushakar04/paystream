package com.paystream.recon.messaging;

import com.paystream.events.TopicSpec;
import com.paystream.events.Topics;
import java.time.Duration;
import java.util.List;

/** The topics reconciliation-service reads and owns (phase-09 §2.9, §5.2). */
public final class ReconTopics {

    public static final String GROUP = "reconciliation-service";

    /** Read, into projections: our outcomes, money payment-service moved, the books. */
    public static final List<TopicSpec> SOURCES =
            List.of(Topics.AUTHORIZATION_REPLIES, Topics.PAYMENT_EVENTS, Topics.LEDGER_EVENTS);

    /** Owned: {@code reconciliation.discrepancy_detected} (and, from 9d, outcome_resolved). */
    public static final TopicSpec RECONCILIATION_EVENTS = Topics.RECONCILIATION_EVENTS;

    /**
     * Owned: one dead-letter topic per source, {@code <topic>.<group>.dlt} (blueprint §9.1), same
     * partitions as the source, 30 days to investigate and replay. A message here is a fact
     * reconciliation doesn't have: its next runs may report a discrepancy that isn't one.
     */
    public static TopicSpec dlt(TopicSpec source) {
        return new TopicSpec(
                source.name() + "." + GROUP + ".dlt",
                source.partitions(),
                Duration.ofDays(30),
                TopicSpec.CleanupPolicy.DELETE,
                TopicSpec.KeyStrategy.AGGREGATE_ID);
    }

    private ReconTopics() {}
}
