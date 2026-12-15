package com.paystream.inbox;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import org.junit.jupiter.api.Test;

class InboxPropertiesTest {

    @Test
    void defaultsKeepRecordsLongerThanAnyTopic() {
        assertThat(InboxProperties.defaults().retention())
                .isGreaterThan(InboxProperties.LONGEST_TOPIC_RETENTION);
    }

    /** A record purged while its event can still be replayed lets the replay apply it again. */
    @Test
    void aRetentionNotLongerThanTheTopicsIsRefused() {
        assertThatThrownBy(() ->
                        new InboxProperties(true, Duration.ofDays(7), Duration.ofHours(1), 10, 10))
                .hasMessageContaining("must be longer than 7 days");
    }

    @Test
    void sizesAndIntervalMustBePositive() {
        assertThatThrownBy(
                        () -> new InboxProperties(true, Duration.ofDays(14), Duration.ZERO, 10, 10))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() ->
                        new InboxProperties(true, Duration.ofDays(14), Duration.ofHours(1), 0, 10))
                .isInstanceOf(IllegalStateException.class);
    }
}
