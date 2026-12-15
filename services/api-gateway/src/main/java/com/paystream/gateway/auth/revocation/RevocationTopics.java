package com.paystream.gateway.auth.revocation;

import com.paystream.events.TopicSpec;
import com.paystream.events.Topics;
import java.time.Duration;

/** The topics the revocation consumer reads and owns (Phase 6, §2.7, §2.8). */
public final class RevocationTopics {

    /** Read: produced by merchant-service. */
    public static final TopicSpec SOURCE = Topics.MERCHANT_EVENTS;

    /** The durable consumer group that keeps Redis (L2) clean. */
    public static final String GROUP = "api-gateway";

    /**
     * Owned by the gateway: poison messages from {@link #SOURCE}, named {@code <topic>.<group>.dlt}
     * (blueprint §9.1). Same partition count, so a dead letter keeps its source partition; 30 days
     * to investigate and replay.
     */
    public static final TopicSpec DLT =
            new TopicSpec(
                    SOURCE.name() + "." + GROUP + ".dlt",
                    SOURCE.partitions(),
                    Duration.ofDays(30),
                    TopicSpec.CleanupPolicy.DELETE,
                    TopicSpec.KeyStrategy.MERCHANT_ID);

    private RevocationTopics() {}
}
