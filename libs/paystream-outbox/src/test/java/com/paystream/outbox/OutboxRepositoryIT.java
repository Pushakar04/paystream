package com.paystream.outbox;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

class OutboxRepositoryIT extends AbstractOutboxIT {

    private static final Fence NO_FENCE_NEEDED = new Fence("t", 1);

    private void leaseFor(Fence fence) {
        jdbc.update(
                "UPDATE outbox_relay_lease SET owner = ?, token = ?, expires_at = NOW(6) + INTERVAL"
                        + " 1 HOUR",
                fence.owner(),
                fence.token());
    }

    @Test
    void pendingRowsComeInIdOrderAndPublishedOnesDont() {
        write(IntStream.range(0, 5).mapToObj(i -> TestEvents.paymentCreated("pay_x", 1)).toList());
        List<OutboxRow> all = repository.findPending(10);
        leaseFor(NO_FENCE_NEEDED);
        repository.markPublished(List.of(all.get(1).id(), all.get(3).id()), NO_FENCE_NEEDED);

        List<OutboxRow> pending = repository.findPending(10);

        assertThat(pending)
                .extracting(OutboxRow::id)
                .containsExactly(all.get(0).id(), all.get(2).id(), all.get(4).id());
        assertThat(repository.findPending(2)).hasSize(2);
    }

    /**
     * Reproduced before the fix: at 2,048 rows, with statistics that say "mostly pending" (a
     * backlog, and right after it drained), MySQL chose PRIMARY for the fetch and a full scan (key
     * = null) for the stats.
     */
    @Test
    void thePendingQueriesReadThePendingIndexWhateverTheStatisticsSay() {
        write(IntStream.range(0, 4).mapToObj(i -> TestEvents.paymentCreated("pay_x", 1)).toList());
        for (int i = 0; i < 9; i++) { // 2,048 rows
            jdbc.update(
                    """
                    INSERT INTO outbox_events (event_id, event_type, event_version, aggregate_type,
                           aggregate_id, aggregate_version, topic, partition_key, payload, created_at)
                    SELECT UUID_TO_BIN(UUID()), event_type, event_version, aggregate_type,
                           aggregate_id, aggregate_version, topic, partition_key, payload, created_at
                      FROM outbox_events
                    """);
        }
        jdbc.execute("ANALYZE TABLE outbox_events");
        assertPendingIndex("a backlog: everything pending");

        // the backlog drains: one row left, statistics not refreshed yet
        jdbc.update(
                "UPDATE outbox_events SET published_at = NOW(6)"
                        + " WHERE id < (SELECT m FROM (SELECT MAX(id) AS m FROM outbox_events) t)");
        assertPendingIndex("just drained, stale statistics");
    }

    private void assertPendingIndex(String situation) {
        for (String sql :
                List.of(
                        OutboxRepository.FIND_PENDING.replace(":limit", "200"),
                        OutboxRepository.PENDING_STATS)) {
            Map<String, Object> plan = jdbc.queryForList("EXPLAIN " + sql).get(0);
            assertThat(plan.get("key")).as(situation + ": " + sql).isEqualTo("idx_outbox_pending");
            assertThat(String.valueOf(plan.get("Extra"))).doesNotContain("filesort");
        }
    }

    @Test
    void markingTwiceCountsOnce() {
        write(List.of(TestEvents.paymentCreated("pay_x", 1)));
        long id = repository.findPending(1).get(0).id();
        leaseFor(NO_FENCE_NEEDED);

        assertThat(repository.markPublished(List.of(id), NO_FENCE_NEEDED)).hasValue(1);
        assertThat(repository.markPublished(List.of(id), NO_FENCE_NEEDED)).hasValue(0);
        assertThat(jdbc.queryForObject("SELECT publish_attempts FROM outbox_events", Integer.class))
                .isEqualTo(1);
    }

    @Test
    void aFailureIsCountedWithItsReasonAndClearedOnSuccess() {
        write(List.of(TestEvents.paymentCreated("pay_x", 1)));
        long id = repository.findPending(1).get(0).id();
        leaseFor(NO_FENCE_NEEDED);

        repository.recordFailure(id, "TimeoutException: " + "x".repeat(400), NO_FENCE_NEEDED);
        Map<String, Object> failed =
                jdbc.queryForMap("SELECT publish_attempts, last_error FROM outbox_events");
        assertThat(((Number) failed.get("publish_attempts")).intValue()).isEqualTo(1);
        assertThat((String) failed.get("last_error")).startsWith("TimeoutException").hasSize(255);
        assertThat(repository.findPending(1).get(0).publishAttempts()).isEqualTo(1);

        repository.markPublished(List.of(id), NO_FENCE_NEEDED);
        Map<String, Object> ok =
                jdbc.queryForMap("SELECT publish_attempts, last_error FROM outbox_events");
        assertThat(((Number) ok.get("publish_attempts")).intValue()).isEqualTo(2);
        assertThat(ok.get("last_error")).isNull();
    }

    @Test
    void purgeDeletesOnlyOldPublishedRowsAndNeverPendingOnes() {
        write(IntStream.range(0, 4).mapToObj(i -> TestEvents.paymentCreated("pay_x", 1)).toList());
        List<OutboxRow> rows = repository.findPending(10);
        // row 0: published 8 days ago · row 1: published 1 day ago · row 2: pending, created 30
        // days ago
        jdbc.update(
                "UPDATE outbox_events SET published_at = NOW(6) - INTERVAL 8 DAY WHERE id = ?",
                rows.get(0).id());
        jdbc.update(
                "UPDATE outbox_events SET published_at = NOW(6) - INTERVAL 1 DAY WHERE id = ?",
                rows.get(1).id());
        jdbc.update(
                "UPDATE outbox_events SET created_at = NOW(6) - INTERVAL 30 DAY WHERE id = ?",
                rows.get(2).id());

        int deleted = repository.deletePublishedOlderThan(Duration.ofDays(7), 1000);

        assertThat(deleted).isEqualTo(1);
        assertThat(jdbc.queryForList("SELECT id FROM outbox_events ORDER BY id", Long.class))
                .containsExactly(rows.get(1).id(), rows.get(2).id(), rows.get(3).id());
    }

    @Test
    void purgeRespectsTheBatchLimit() {
        write(IntStream.range(0, 5).mapToObj(i -> TestEvents.paymentCreated("pay_x", 1)).toList());
        jdbc.update("UPDATE outbox_events SET published_at = NOW(6) - INTERVAL 8 DAY");

        assertThat(repository.deletePublishedOlderThan(Duration.ofDays(7), 2)).isEqualTo(2);
        assertThat(repository.deletePublishedOlderThan(Duration.ofDays(7), 2)).isEqualTo(2);
        assertThat(repository.deletePublishedOlderThan(Duration.ofDays(7), 2)).isEqualTo(1);
    }

    @Test
    void statsReportBacklogAgeAndWorstRow() {
        assertThat(repository.pendingStats()).isEqualTo(new PendingStats(0, 0, 0));

        write(IntStream.range(0, 3).mapToObj(i -> TestEvents.paymentCreated("pay_x", 1)).toList());
        jdbc.update(
                "UPDATE outbox_events SET created_at = NOW(6) - INTERVAL 90 SECOND,"
                        + " publish_attempts = 4 ORDER BY id LIMIT 1");

        PendingStats stats = repository.pendingStats();
        assertThat(stats.pending()).isEqualTo(3);
        assertThat(stats.oldestAgeSeconds()).isBetween(89.0, 120.0);
        assertThat(stats.maxAttempts()).isEqualTo(4);
    }

    /**
     * Design §4.1: the pending scan and the purge both use idx_outbox_pending, without a filesort,
     * on a table where most rows are published (the normal state).
     */
    @Test
    void pendingScanAndPurgeUseThePendingIndex() {
        jdbc.execute(
                """
                INSERT INTO outbox_events (event_id, event_type, event_version, aggregate_type,
                  aggregate_id, aggregate_version, topic, partition_key, payload, created_at, published_at)
                WITH RECURSIVE n(i) AS (SELECT 1 UNION ALL SELECT i + 1 FROM n WHERE i < 1000)
                SELECT UUID_TO_BIN(UUID()), 'payment.created', 1, 'payment', UUID_TO_BIN(UUID()), 1,
                       'paystream.payment.events.v1', CONCAT('pay_', i, '_', k), x'7B7D', NOW(6),
                       IF(i % 100 = 0, NULL, NOW(6) - INTERVAL (i % 10) DAY)
                  FROM n CROSS JOIN (SELECT 1 AS k UNION ALL SELECT 2 UNION ALL SELECT 3
                                     UNION ALL SELECT 4 UNION ALL SELECT 5) copies
                """);
        jdbc.execute("ANALYZE TABLE outbox_events");

        Map<String, Object> scan =
                jdbc.queryForMap(
                        "EXPLAIN SELECT id, payload FROM outbox_events WHERE published_at IS NULL"
                                + " ORDER BY id LIMIT 200");
        Map<String, Object> purge =
                jdbc.queryForMap(
                        "EXPLAIN DELETE FROM outbox_events WHERE published_at < NOW(6) - INTERVAL 7"
                                + " DAY ORDER BY published_at LIMIT 1000");

        assertThat(scan.get("key")).isEqualTo("idx_outbox_pending");
        assertThat(String.valueOf(scan.get("Extra"))).doesNotContain("filesort");
        assertThat(purge.get("key")).isEqualTo("idx_outbox_pending");
        assertThat(String.valueOf(purge.get("Extra"))).doesNotContain("filesort");
    }
}
