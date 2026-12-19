package com.paystream.outbox;

import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.OptionalInt;
import java.util.UUID;
import javax.sql.DataSource;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * All SQL on {@code outbox_events}. Plain JDBC: the relay reads raw bytes in batches and marks by
 * id, a JPA persistence context would only add cost (design §3).
 *
 * <p>Every timestamp comes from the database clock ({@code NOW(6)}), never from an application
 * clock, so instances with skewed clocks still agree on ages and on lease expiry.
 *
 * <p>{@link #insert} joins the caller's transaction (the business transaction, via the shared
 * {@link DataSource}). The relay's fenced writes run in short transactions of their own.
 */
public class OutboxRepository {

    /*
     * FORCE INDEX on the pending queries. When MySQL's statistics say most rows are pending (a
     * backlog, or just after one drained, until the statistics catch up), it walks the primary key
     * for ORDER BY id LIMIT n and full-scans for the stats: every published row kept for the
     * retention period is read to find the few pending ones, on every poll. (published_at, id) is
     * the only cheap way to find pending rows, whatever the statistics say.
     * OutboxRepositoryIT.thePendingQueriesReadThePendingIndexWhateverTheStatisticsSay
     */

    static final String FIND_PENDING =
            """
            SELECT id, event_type, event_version, topic, partition_key, payload, publish_attempts
              FROM outbox_events FORCE INDEX (idx_outbox_pending)
             WHERE published_at IS NULL
             ORDER BY id
             LIMIT :limit
            """;

    static final String PENDING_STATS =
            """
            SELECT COUNT(*) AS pending,
                   COALESCE(TIMESTAMPDIFF(MICROSECOND, MIN(created_at), NOW(6)), 0) AS oldest_us,
                   COALESCE(MAX(publish_attempts), 0) AS max_attempts
              FROM outbox_events FORCE INDEX (idx_outbox_pending)
             WHERE published_at IS NULL
            """;

    static final String LEASE_NAME = "outbox-relay";

    private static final int MAX_ERROR_LENGTH = 255;

    private final NamedParameterJdbcTemplate jdbc;
    private final TransactionTemplate tx;

    public OutboxRepository(DataSource dataSource) {
        this.jdbc = new NamedParameterJdbcTemplate(dataSource);
        // Own transaction manager on the same DataSource: the relay's transactions are never
        // nested in a business transaction, and this keeps the library independent of whether the
        // service uses JPA.
        this.tx = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
    }

    void insert(NewOutboxRow row) {
        jdbc.update(
                """
                INSERT INTO outbox_events
                  (event_id, event_type, event_version, aggregate_type, aggregate_id,
                   aggregate_version, topic, partition_key, payload, created_at)
                VALUES
                  (:eventId, :eventType, :eventVersion, :aggregateType, :aggregateId,
                   :aggregateVersion, :topic, :partitionKey, :payload, NOW(6))
                """,
                new MapSqlParameterSource()
                        .addValue("eventId", bytes(row.eventId()))
                        .addValue("eventType", row.eventType())
                        .addValue("eventVersion", row.eventVersion())
                        .addValue("aggregateType", row.aggregateType())
                        .addValue("aggregateId", bytes(row.aggregateId()))
                        .addValue("aggregateVersion", row.aggregateVersion())
                        .addValue("topic", row.topic())
                        .addValue("partitionKey", row.partitionKey())
                        .addValue("payload", row.payload()));
    }

    /**
     * Pending rows in publish order. No lock: under READ COMMITTED this is a plain consistent read
     * of committed rows, it blocks no writer (design §2.4, §4.1).
     */
    public List<OutboxRow> findPending(int limit) {
        return jdbc.query(
                FIND_PENDING,
                Map.of("limit", limit),
                (rs, n) ->
                        new OutboxRow(
                                rs.getLong("id"),
                                rs.getString("event_type"),
                                rs.getInt("event_version"),
                                rs.getString("topic"),
                                rs.getString("partition_key"),
                                rs.getBytes("payload"),
                                rs.getInt("publish_attempts")));
    }

    /**
     * Marks rows as published if, and only if, {@code fence} still holds the lease.
     *
     * <p>{@code SELECT … FOR SHARE} on the lease row blocks a takeover (which needs an exclusive
     * lock to bump the token) until this transaction commits, so the check and the update are
     * atomic.
     *
     * @return the number of rows marked, or empty if the lease has moved on (this instance must
     *     stop acting as leader)
     */
    public OptionalInt markPublished(List<Long> ids, Fence fence) {
        if (ids.isEmpty()) {
            return OptionalInt.of(0);
        }
        return fenced(
                fence,
                () ->
                        jdbc.update(
                                """
                                UPDATE outbox_events
                                   SET published_at = NOW(6),
                                       publish_attempts = publish_attempts + 1,
                                       last_error = NULL
                                 WHERE id IN (:ids) AND published_at IS NULL
                                """,
                                Map.of("ids", ids)));
    }

    /** Counts a failed attempt on the row that blocked the batch; fenced like a mark. */
    public OptionalInt recordFailure(long id, String error, Fence fence) {
        String trimmed =
                error == null
                        ? null
                        : error.length() > MAX_ERROR_LENGTH
                                ? error.substring(0, MAX_ERROR_LENGTH)
                                : error;
        return fenced(
                fence,
                () ->
                        jdbc.update(
                                """
                                UPDATE outbox_events
                                   SET publish_attempts = publish_attempts + 1, last_error = :error
                                 WHERE id = :id AND published_at IS NULL
                                """,
                                new MapSqlParameterSource()
                                        .addValue("id", id)
                                        .addValue("error", trimmed)));
    }

    /**
     * Deletes up to {@code limit} rows published more than {@code age} ago. Pending rows ({@code
     * published_at IS NULL}) never match {@code <}, so they are never deleted.
     */
    public int deletePublishedOlderThan(Duration age, int limit) {
        return jdbc.update(
                """
                DELETE FROM outbox_events
                 WHERE published_at < NOW(6) - INTERVAL :ageMicros MICROSECOND
                 ORDER BY published_at
                 LIMIT :limit
                """,
                new MapSqlParameterSource()
                        .addValue("ageMicros", age.toNanos() / 1_000)
                        .addValue("limit", limit));
    }

    public PendingStats pendingStats() {
        return jdbc.queryForObject(
                PENDING_STATS,
                Map.of(),
                (rs, n) ->
                        new PendingStats(
                                rs.getLong("pending"),
                                rs.getLong("oldest_us") / 1_000_000.0,
                                rs.getInt("max_attempts")));
    }

    private OptionalInt fenced(Fence fence, java.util.function.IntSupplier update) {
        return tx.execute(status -> {
            List<Long> token =
                    jdbc.queryForList(
                            """
                            SELECT token FROM outbox_relay_lease
                             WHERE name = :name AND owner = :owner
                             FOR SHARE
                            """,
                            Map.of("name", LEASE_NAME, "owner", fence.owner()),
                            Long.class);
            if (token.size() != 1 || token.get(0) != fence.token()) {
                return OptionalInt.empty();
            }
            return OptionalInt.of(update.getAsInt());
        });
    }

    static byte[] bytes(UUID uuid) {
        return ByteBuffer.allocate(16)
                .putLong(uuid.getMostSignificantBits())
                .putLong(uuid.getLeastSignificantBits())
                .array();
    }
}
