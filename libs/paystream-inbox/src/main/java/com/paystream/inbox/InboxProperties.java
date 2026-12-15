package com.paystream.inbox;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * {@code paystream.inbox.*}.
 *
 * <p>{@code retention} must be longer than any window in which a duplicate can still arrive. The
 * longest is a replay from the start of a topic: 7 days for replies. 14 days leaves a margin; a
 * record purged earlier would let a replayed event be applied again.
 */
@ConfigurationProperties("paystream.inbox")
public record InboxProperties(
        @DefaultValue("true") boolean purgeEnabled,
        @DefaultValue("14d") Duration retention,
        @DefaultValue("1h") Duration purgeInterval,
        @DefaultValue("1000") int purgeBatchSize,
        @DefaultValue("100") int purgeMaxBatchesPerRun) {

    /** Kafka's longest topic retention in Paystream (payment events, replies). */
    static final Duration LONGEST_TOPIC_RETENTION = Duration.ofDays(7);

    public InboxProperties {
        if (retention == null || retention.compareTo(LONGEST_TOPIC_RETENTION) <= 0) {
            throw new IllegalStateException(
                    "paystream.inbox.retention must be longer than "
                            + LONGEST_TOPIC_RETENTION.toDays()
                            + " days (topic retention), or replayed events would be applied again");
        }
        if (purgeInterval == null || purgeInterval.isNegative() || purgeInterval.isZero()) {
            throw new IllegalStateException("paystream.inbox.purge-interval must be positive");
        }
        if (purgeBatchSize < 1 || purgeMaxBatchesPerRun < 1) {
            throw new IllegalStateException("paystream.inbox purge sizes must be positive");
        }
    }

    public static InboxProperties defaults() {
        return new InboxProperties(true, Duration.ofDays(14), Duration.ofHours(1), 1000, 100);
    }
}
