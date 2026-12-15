package com.paystream.authorization.infrastructure;

import com.paystream.events.TopicSpec;
import com.paystream.events.Topics;
import java.time.Duration;

/** The topics authorization-service reads and owns (design §5.2). */
public final class CommandTopics {

    /** Read: produced by payment-service's saga (7c). */
    public static final TopicSpec SOURCE = Topics.AUTHORIZATION_COMMANDS;

    public static final String GROUP = "authorization-service";

    /** Owned: replies, produced through the outbox. */
    public static final TopicSpec REPLIES = Topics.AUTHORIZATION_REPLIES;

    /**
     * Owned: commands this service rejected, {@code <topic>.<group>.dlt} (blueprint §9.1). Same
     * partition count as the source, so a dead letter keeps its partition; 30 days to investigate
     * and replay (same as the gateway's).
     */
    public static final TopicSpec DLT =
            new TopicSpec(
                    SOURCE.name() + "." + GROUP + ".dlt",
                    SOURCE.partitions(),
                    Duration.ofDays(30),
                    TopicSpec.CleanupPolicy.DELETE,
                    TopicSpec.KeyStrategy.AGGREGATE_ID);

    private CommandTopics() {}
}
