package com.paystream.events;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import org.junit.jupiter.api.Test;

/**
 * Pins the topic contract. Partition counts in particular: adding partitions to a keyed topic moves
 * keys and breaks per-key ordering at that moment (§2.7), so a change here must be a deliberate,
 * reviewed migration, never a casual edit.
 */
class TopicsTest {

    @Test
    void paymentEvents() {
        assertThat(Topics.PAYMENT_EVENTS)
                .isEqualTo(
                        new TopicSpec(
                                "paystream.payment.events.v1",
                                12,
                                Duration.ofDays(7),
                                TopicSpec.CleanupPolicy.DELETE,
                                TopicSpec.KeyStrategy.AGGREGATE_ID));
        assertThat(Topics.PAYMENT_EVENTS.retentionMs()).isEqualTo("604800000");
    }

    @Test
    void merchantEventsAreDeletedNotCompacted() {
        assertThat(Topics.MERCHANT_EVENTS)
                .isEqualTo(
                        new TopicSpec(
                                "paystream.merchant.events.v1",
                                3,
                                Duration.ofDays(7),
                                TopicSpec.CleanupPolicy.DELETE,
                                TopicSpec.KeyStrategy.MERCHANT_ID));
        assertThat(TopicSpec.CleanupPolicy.values())
                .containsExactly(TopicSpec.CleanupPolicy.DELETE);
    }

    @Test
    void authorizationCommandsAndRepliesAreKeyedByPayment() {
        assertThat(Topics.AUTHORIZATION_COMMANDS)
                .isEqualTo(
                        new TopicSpec(
                                "paystream.authorization.commands.v1",
                                12,
                                Duration.ofDays(3),
                                TopicSpec.CleanupPolicy.DELETE,
                                TopicSpec.KeyStrategy.AGGREGATE_ID));
        assertThat(Topics.AUTHORIZATION_REPLIES)
                .isEqualTo(
                        new TopicSpec(
                                "paystream.authorization.replies.v1",
                                12,
                                Duration.ofDays(7),
                                TopicSpec.CleanupPolicy.DELETE,
                                TopicSpec.KeyStrategy.AGGREGATE_ID));
        var command = Fixtures.envelope(EventType.AUTHORIZE_PAYMENT_V1);
        var reply = Fixtures.envelope(EventType.AUTHORIZATION_APPROVED_V1);
        assertThat(Topics.AUTHORIZATION_COMMANDS.keyFor(command)).isEqualTo(Fixtures.PAYMENT);
        assertThat(Topics.AUTHORIZATION_REPLIES.keyFor(reply)).isEqualTo(Fixtures.PAYMENT);
    }

    /**
     * A command and its reply for one payment land on the same partition number of their topics
     * only because both have 12 partitions and the same key. Nothing relies on that today, but
     * changing one count alone would silently break any future co-partitioned join.
     */
    @Test
    void commandAndReplyTopicsHaveTheSamePartitionCountAsPaymentEvents() {
        assertThat(Topics.AUTHORIZATION_COMMANDS.partitions())
                .isEqualTo(Topics.AUTHORIZATION_REPLIES.partitions())
                .isEqualTo(Topics.PAYMENT_EVENTS.partitions());
    }

    @Test
    void paymentEventsAreKeyedByPaymentAndMerchantEventsByMerchant() {
        var cancelled = Fixtures.envelope(EventType.PAYMENT_CANCELLED_V1);
        var revoked = Fixtures.envelope(EventType.API_KEY_REVOKED_V1);

        assertThat(Topics.PAYMENT_EVENTS.keyFor(cancelled)).isEqualTo(Fixtures.PAYMENT);
        assertThat(Topics.MERCHANT_EVENTS.keyFor(revoked)).isEqualTo(Fixtures.MERCHANT);
    }

    @Test
    void anEventCannotBeKeyedForAnotherTopic() {
        var cancelled = Fixtures.envelope(EventType.PAYMENT_CANCELLED_V1);
        assertThatThrownBy(() -> Topics.MERCHANT_EVENTS.keyFor(cancelled))
                .hasMessageContaining("is not published on paystream.merchant.events.v1");
    }

    /**
     * Phase 8 §5.2: keyed by payment, so a payment's entries (capture, later refunds) stay ordered.
     */
    @Test
    void ledgerEventsAreKeyedByPayment() {
        assertThat(Topics.LEDGER_EVENTS)
                .isEqualTo(
                        new TopicSpec(
                                "paystream.ledger.events.v1",
                                6,
                                Duration.ofDays(7),
                                TopicSpec.CleanupPolicy.DELETE,
                                TopicSpec.KeyStrategy.AGGREGATE_ID));
        var posted = Fixtures.envelope(EventType.LEDGER_ENTRY_POSTED_V1);
        assertThat(Topics.LEDGER_EVENTS.keyFor(posted)).isEqualTo(Fixtures.PAYMENT);
    }

    @Test
    void everyEventTypeIsOnAKnownTopic() {
        for (EventType type : EventType.values()) {
            assertThat(Topics.all()).contains(type.topic());
        }
    }

    @Test
    void headersCopyTypeAndVersionFromTheValue() {
        var envelope = Fixtures.envelope(EventType.PAYMENT_CREATED_V1);
        assertThat(EventHeaders.of(envelope))
                .containsExactly(
                        java.util.Map.entry("event_type", "payment.created"),
                        java.util.Map.entry("event_version", "1"),
                        java.util.Map.entry("content-type", "application/json"));
    }
}
