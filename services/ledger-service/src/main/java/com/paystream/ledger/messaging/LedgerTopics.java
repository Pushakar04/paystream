package com.paystream.ledger.messaging;

import com.paystream.events.TopicSpec;
import com.paystream.events.Topics;
import java.time.Duration;

/** The topics ledger-service reads and owns (Phase 8 §5.2). */
public final class LedgerTopics {

    /** Read: every payment event; the ledger books {@code payment.captured} (P8-1). */
    public static final TopicSpec SOURCE = Topics.PAYMENT_EVENTS;

    public static final String GROUP = "ledger-service";

    /** Owned: {@code ledger.entry_posted}, produced through the outbox (P8-8). */
    public static final TopicSpec LEDGER_EVENTS = Topics.LEDGER_EVENTS;

    /**
     * Owned: payment events the ledger could not book, {@code <topic>.<group>.dlt} (blueprint
     * §9.1). A message here is money not in the books: P1 (blueprint §14 F7). Same partition count
     * as the source, 30 days to investigate and replay.
     */
    public static final TopicSpec DLT =
            new TopicSpec(
                    SOURCE.name() + "." + GROUP + ".dlt",
                    SOURCE.partitions(),
                    Duration.ofDays(30),
                    TopicSpec.CleanupPolicy.DELETE,
                    TopicSpec.KeyStrategy.AGGREGATE_ID);

    private LedgerTopics() {}
}
