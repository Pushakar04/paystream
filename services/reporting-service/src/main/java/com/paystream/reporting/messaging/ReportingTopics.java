package com.paystream.reporting.messaging;

import com.paystream.events.TopicSpec;
import com.paystream.events.Topics;
import java.time.Duration;
import java.util.List;

/** The topics reporting-service reads and owns (phase-12 §2.2, P12-10). */
public final class ReportingTopics {

    public static final String GROUP = "reporting-service";

    /**
     * Read: payment events (status, amounts, refunds) and ledger events (fees). Not reconciliation
     * events: a resolution comes back as a normal payment event, and reading both would count it
     * twice. Not merchant events: nothing in a report needs them.
     */
    public static final List<TopicSpec> SOURCES =
            List.of(Topics.PAYMENT_EVENTS, Topics.LEDGER_EVENTS);

    /**
     * Owned: one dead-letter topic per source, {@code <topic>.<group>.dlt} (blueprint §9.1), same
     * partitions as the source, 30 days to investigate and replay. A message here is missing from
     * the read models until it is replayed.
     */
    public static TopicSpec dlt(TopicSpec source) {
        return dlt(source, GROUP);
    }

    /** The dead-letter topic of {@code source} for consumer group {@code group}. */
    public static TopicSpec dlt(TopicSpec source, String group) {
        return new TopicSpec(
                source.name() + "." + group + ".dlt",
                source.partitions(),
                Duration.ofDays(30),
                TopicSpec.CleanupPolicy.DELETE,
                TopicSpec.KeyStrategy.AGGREGATE_ID);
    }

    private ReportingTopics() {}
}
