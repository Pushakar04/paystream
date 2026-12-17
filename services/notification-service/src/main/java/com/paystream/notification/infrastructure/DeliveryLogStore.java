package com.paystream.notification.infrastructure;

import static com.paystream.notification.infrastructure.Binary.bytes;
import static com.paystream.notification.infrastructure.Binary.uuid;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * The delivery log, read side (design §5.1). Every query is scoped by the merchant and hides
 * deliveries of DELETED endpoints (the endpoint is gone for the merchant, so is its log).
 */
@Repository
public class DeliveryLogStore {

    /** One delivery with its latest recorded attempt ({@code null} before the first result). */
    public record Entry(
            UUID id,
            UUID eventId,
            String eventType,
            UUID endpointId,
            boolean livemode,
            String endpointStatus,
            String status,
            int attempts,
            Instant nextAttemptAt,
            String deadReason,
            boolean redelivery,
            Instant createdAt,
            Instant completedAt,
            Attempt lastAttempt) {}

    public record Attempt(
            int attempt,
            boolean redelivery,
            Instant startedAt,
            int durationMs,
            Integer statusCode,
            String errorKind) {}

    /** A public event as it was sent (the body bytes, unchanged). */
    public record StoredEvent(UUID id, boolean livemode, String type, byte[] body) {}

    private static final String SELECT =
            "SELECT d.id, d.event_id, ev.type, d.endpoint_id, e.livemode,"
                    + " e.status AS endpoint_status, d.status, d.attempts, d.next_attempt_at,"
                    + " d.dead_reason, d.redelivery, d.created_at, d.completed_at,"
                    + " a.attempt AS a_attempt, a.redelivery AS a_redelivery,"
                    + " a.started_at AS a_started_at, a.duration_ms AS a_duration_ms,"
                    + " a.status_code AS a_status_code, a.error_kind AS a_error_kind"
                    + " FROM webhook_deliveries d"
                    + " JOIN webhook_endpoints e ON e.id = d.endpoint_id"
                    + " JOIN webhook_events ev ON ev.id = d.event_id"
                    + " LEFT JOIN webhook_delivery_attempts a ON a.delivery_id = d.id"
                    + " AND a.attempt = (SELECT MAX(x.attempt) FROM webhook_delivery_attempts x"
                    + " WHERE x.delivery_id = d.id)"
                    + " WHERE e.merchant_id = ? AND e.status <> 'DELETED'";

    private final JdbcTemplate jdbc;

    public DeliveryLogStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public Optional<Entry> find(UUID merchantId, UUID deliveryId) {
        return jdbc
                .query(SELECT + " AND d.id = ?", this::entry, bytes(merchantId), bytes(deliveryId))
                .stream()
                .findFirst();
    }

    /** The event's deliveries, one per endpoint, oldest endpoint first. */
    public List<Entry> forEvent(UUID merchantId, UUID eventId) {
        return jdbc.query(
                SELECT + " AND d.event_id = ? ORDER BY d.created_at, d.id",
                this::entry,
                bytes(merchantId),
                bytes(eventId));
    }

    /**
     * The endpoint's log, newest first.
     *
     * @param status null for all
     * @param after the cursor (the last delivery of the previous page), null for the first page
     * @param limit rows wanted; the caller asks for one more to learn whether there is a next page
     */
    public List<Entry> forEndpoint(
            UUID merchantId, UUID endpointId, String status, Cursor after, int limit) {
        StringBuilder sql = new StringBuilder(SELECT).append(" AND d.endpoint_id = ?");
        List<Object> args = new ArrayList<>(List.of(bytes(merchantId), bytes(endpointId)));
        if (status != null) {
            sql.append(" AND d.status = ?");
            args.add(status);
        }
        if (after != null) {
            sql.append(" AND (d.created_at < ? OR (d.created_at = ? AND d.id < ?))");
            args.add(Timestamp.from(after.createdAt()));
            args.add(Timestamp.from(after.createdAt()));
            args.add(bytes(after.id()));
        }
        sql.append(" ORDER BY d.created_at DESC, d.id DESC LIMIT ?");
        args.add(limit);
        return jdbc.query(sql.toString(), this::entry, args.toArray());
    }

    public record Cursor(UUID id, Instant createdAt) {}

    /** The cursor for {@code starting_after}: only a delivery of this endpoint qualifies. */
    public Optional<Cursor> cursor(UUID endpointId, UUID deliveryId) {
        return jdbc
                .query(
                        "SELECT created_at FROM webhook_deliveries WHERE id = ? AND endpoint_id ="
                                + " ?",
                        (rs, i) ->
                                new Cursor(deliveryId, rs.getTimestamp("created_at").toInstant()),
                        bytes(deliveryId),
                        bytes(endpointId))
                .stream()
                .findFirst();
    }

    public List<Attempt> attempts(UUID deliveryId) {
        return jdbc.query(
                "SELECT attempt, redelivery, started_at, duration_ms, status_code, error_kind"
                        + " FROM webhook_delivery_attempts WHERE delivery_id = ? ORDER BY attempt",
                (rs, i) ->
                        new Attempt(
                                rs.getInt("attempt"),
                                rs.getBoolean("redelivery"),
                                rs.getTimestamp("started_at").toInstant(),
                                rs.getInt("duration_ms"),
                                rs.getObject("status_code", Integer.class),
                                rs.getString("error_kind")),
                bytes(deliveryId));
    }

    public Optional<StoredEvent> event(UUID merchantId, UUID eventId) {
        return jdbc
                .query(
                        "SELECT id, livemode, type, body FROM webhook_events"
                                + " WHERE id = ? AND merchant_id = ?",
                        (rs, i) ->
                                new StoredEvent(
                                        uuid(rs.getBytes("id")),
                                        rs.getBoolean("livemode"),
                                        rs.getString("type"),
                                        rs.getBytes("body")),
                        bytes(eventId),
                        bytes(merchantId))
                .stream()
                .findFirst();
    }

    private Entry entry(ResultSet rs, int row) throws SQLException {
        Integer attempt = rs.getObject("a_attempt", Integer.class);
        Attempt last =
                attempt == null
                        ? null
                        : new Attempt(
                                attempt,
                                rs.getBoolean("a_redelivery"),
                                rs.getTimestamp("a_started_at").toInstant(),
                                rs.getInt("a_duration_ms"),
                                rs.getObject("a_status_code", Integer.class),
                                rs.getString("a_error_kind"));
        return new Entry(
                uuid(rs.getBytes("id")),
                uuid(rs.getBytes("event_id")),
                rs.getString("type"),
                uuid(rs.getBytes("endpoint_id")),
                rs.getBoolean("livemode"),
                rs.getString("endpoint_status"),
                rs.getString("status"),
                rs.getInt("attempts"),
                instant(rs.getTimestamp("next_attempt_at")),
                rs.getString("dead_reason"),
                rs.getBoolean("redelivery"),
                rs.getTimestamp("created_at").toInstant(),
                instant(rs.getTimestamp("completed_at")),
                last);
    }

    private static Instant instant(Timestamp t) {
        return t == null ? null : t.toInstant();
    }
}
