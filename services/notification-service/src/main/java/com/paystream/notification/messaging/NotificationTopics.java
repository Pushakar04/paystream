package com.paystream.notification.messaging;

import com.paystream.events.TopicSpec;
import com.paystream.events.Topics;
import java.time.Duration;

/** The topic notification-service reads, and the dead-letter topic it owns (design §2.1). */
public final class NotificationTopics {

    /** Read: every payment event; ten of its types are public (P10-3). */
    public static final TopicSpec SOURCE = Topics.PAYMENT_EVENTS;

    public static final String GROUP = "notification-service";

    /**
     * Owned: payment events notification-service could not turn into webhooks, {@code
     * <topic>.<group>.dlt}. A message here is a webhook merchants never got: deploy a fix, replay.
     */
    public static final TopicSpec DLT =
            new TopicSpec(
                    SOURCE.name() + "." + GROUP + ".dlt",
                    SOURCE.partitions(),
                    Duration.ofDays(30),
                    TopicSpec.CleanupPolicy.DELETE,
                    TopicSpec.KeyStrategy.AGGREGATE_ID);

    private NotificationTopics() {}
}
