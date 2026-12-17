package com.paystream.events;

import java.time.Duration;
import java.util.List;

/**
 * Every Paystream topic (decisions P5-5, P5-8; the authorization topics are Phase 7, §5.2).
 *
 * <p>Partition counts are the blueprint's "portfolio" sizing (§9.1), not a measured throughput
 * figure. {@code TopicsTest} pins them, so changing one is a deliberate, reviewed act.
 */
public final class Topics {

    /**
     * All payment (and, later, refund) events, keyed by payment so one payment's events stay
     * ordered.
     */
    public static final TopicSpec PAYMENT_EVENTS =
            new TopicSpec(
                    "paystream.payment.events.v1",
                    12,
                    Duration.ofDays(7),
                    TopicSpec.CleanupPolicy.DELETE,
                    TopicSpec.KeyStrategy.AGGREGATE_ID);

    /**
     * Merchant and API-key events, keyed by merchant. Plain deletion, <b>not</b> compaction:
     * compaction keeps only the last message per merchant, so an {@code api_key.revoked} followed
     * by an {@code api_key.created} would lose the revocation (§2.7, decision P5-7).
     */
    public static final TopicSpec MERCHANT_EVENTS =
            new TopicSpec(
                    "paystream.merchant.events.v1",
                    3,
                    Duration.ofDays(7),
                    TopicSpec.CleanupPolicy.DELETE,
                    TopicSpec.KeyStrategy.MERCHANT_ID);

    /**
     * Commands from the payment saga (payment-service) to authorization-service, keyed by payment:
     * one payment's commands stay ordered and reach one consumer. Three days is enough because a
     * command is only useful while its saga waits; a later replay would be answered from the
     * attempts table anyway (§2.5).
     */
    public static final TopicSpec AUTHORIZATION_COMMANDS =
            new TopicSpec(
                    "paystream.authorization.commands.v1",
                    12,
                    Duration.ofDays(3),
                    TopicSpec.CleanupPolicy.DELETE,
                    TopicSpec.KeyStrategy.AGGREGATE_ID);

    /**
     * Replies from authorization-service to the saga, keyed by payment. Seven days, like payment
     * events: a saga stuck for days can still be replayed.
     */
    public static final TopicSpec AUTHORIZATION_REPLIES =
            new TopicSpec(
                    "paystream.authorization.replies.v1",
                    12,
                    Duration.ofDays(7),
                    TopicSpec.CleanupPolicy.DELETE,
                    TopicSpec.KeyStrategy.AGGREGATE_ID);

    /**
     * The ledger's facts (Phase 8, §5.2), keyed by payment like every other event about a payment:
     * a payment's capture entry and, from Phase 9, its refund entries stay ordered. Six partitions:
     * one event per captured payment, a fraction of the payment topic's traffic. Consumers:
     * reconciliation (Phase 9), reporting (Phase 12).
     */
    public static final TopicSpec LEDGER_EVENTS =
            new TopicSpec(
                    "paystream.ledger.events.v1",
                    6,
                    Duration.ofDays(7),
                    TopicSpec.CleanupPolicy.DELETE,
                    TopicSpec.KeyStrategy.AGGREGATE_ID);

    /**
     * Reconciliation's findings (Phase 9 §5.2): discrepancies from 9c, resolutions of unknown
     * outcomes from 9d. Keyed by payment. Three partitions: a few events per day and file, not per
     * payment.
     */
    public static final TopicSpec RECONCILIATION_EVENTS =
            new TopicSpec(
                    "paystream.reconciliation.events.v1",
                    3,
                    Duration.ofDays(7),
                    TopicSpec.CleanupPolicy.DELETE,
                    TopicSpec.KeyStrategy.AGGREGATE_ID);

    private Topics() {}

    public static List<TopicSpec> all() {
        return List.of(
                PAYMENT_EVENTS,
                MERCHANT_EVENTS,
                AUTHORIZATION_COMMANDS,
                AUTHORIZATION_REPLIES,
                LEDGER_EVENTS,
                RECONCILIATION_EVENTS);
    }
}
