package com.paystream.payment.saga;

import com.paystream.events.TopicSpec;
import com.paystream.events.Topics;
import java.time.Duration;

/** The topics the saga uses (design §5.2). */
public final class SagaTopics {

    /** Owned: payment-service is the only producer (through the outbox). */
    public static final TopicSpec COMMANDS = Topics.AUTHORIZATION_COMMANDS;

    /** Read: produced and provisioned by authorization-service. */
    public static final TopicSpec REPLIES = Topics.AUTHORIZATION_REPLIES;

    /**
     * Owned: replies this service could not handle, {@code <topic>.<group>.dlt} (blueprint §9.1).
     * Same partition count as the source; 30 days to investigate and replay.
     */
    public static final TopicSpec REPLIES_DLT =
            new TopicSpec(
                    REPLIES.name() + "." + SagaService.GROUP + ".dlt",
                    REPLIES.partitions(),
                    Duration.ofDays(30),
                    TopicSpec.CleanupPolicy.DELETE,
                    TopicSpec.KeyStrategy.AGGREGATE_ID);

    private SagaTopics() {}
}
