package com.paystream.notification.infrastructure;

import static com.paystream.notification.infrastructure.Binary.bytes;
import static com.paystream.notification.infrastructure.Binary.uuid;

import com.paystream.notification.endpoint.Endpoint;
import com.paystream.notification.endpoint.Endpoint.DisabledReason;
import com.paystream.notification.endpoint.Endpoint.Status;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/**
 * {@code webhook_endpoints} (JDBC). Every read is scoped by {@code merchant_id}; updates are
 * optimistic ({@code version}), so two concurrent PATCHes can't silently overwrite each other.
 */
@Repository
public class EndpointStore {

    private static final TypeReference<List<String>> STRINGS = new TypeReference<>() {};
    private static final String COLUMNS =
            "id, merchant_id, livemode, url, description, enabled_events, status, disabled_reason,"
                    + " secret_ciphertext, secret_key_id, previous_ciphertext, previous_key_id,"
                    + " previous_expires_at, failing_since, created_at, updated_at, version";

    private final JdbcTemplate jdbc;
    private final JsonMapper json;

    public EndpointStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
        this.json = JsonMapper.builder().build();
    }

    public void insert(Endpoint e) {
        jdbc.update(
                "INSERT INTO webhook_endpoints ("
                        + COLUMNS
                        + ")"
                        + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                bytes(e.id()),
                bytes(e.merchantId()),
                e.livemode(),
                e.url(),
                e.description(),
                json.writeValueAsString(e.enabledEvents()),
                e.status().name(),
                e.disabledReason() == null ? null : e.disabledReason().name(),
                e.secretCiphertext(),
                e.secretKeyId(),
                e.previousCiphertext(),
                e.previousKeyId(),
                ts(e.previousExpiresAt()),
                ts(e.failingSince()),
                ts(e.createdAt()),
                ts(e.updatedAt()),
                e.version());
    }

    /** An endpoint of this merchant that isn't deleted. */
    public Optional<Endpoint> find(UUID merchantId, UUID id) {
        return jdbc
                .query(
                        "SELECT "
                                + COLUMNS
                                + " FROM webhook_endpoints"
                                + " WHERE id = ? AND merchant_id = ? AND status <> 'DELETED'",
                        this::map,
                        bytes(id),
                        bytes(merchantId))
                .stream()
                .findFirst();
    }

    /** Newest first; {@code livemode} null means both modes. Deleted endpoints aren't listed. */
    public List<Endpoint> list(UUID merchantId, Boolean livemode) {
        if (livemode == null) {
            return jdbc.query(
                    "SELECT "
                            + COLUMNS
                            + " FROM webhook_endpoints"
                            + " WHERE merchant_id = ? AND status <> 'DELETED' ORDER BY id DESC",
                    this::map,
                    bytes(merchantId));
        }
        return jdbc.query(
                "SELECT "
                        + COLUMNS
                        + " FROM webhook_endpoints"
                        + " WHERE merchant_id = ? AND livemode = ? AND status <> 'DELETED'"
                        + " ORDER BY id DESC",
                this::map,
                bytes(merchantId),
                livemode);
    }

    public int countNotDeleted(UUID merchantId, boolean livemode) {
        Integer n =
                jdbc.queryForObject(
                        "SELECT COUNT(*) FROM webhook_endpoints"
                                + " WHERE merchant_id = ? AND livemode = ? AND status <> 'DELETED'",
                        Integer.class,
                        bytes(merchantId),
                        livemode);
        return n == null ? 0 : n;
    }

    /**
     * Writes every mutable column if the row is still at {@code e.version()}.
     *
     * @return false when someone else changed the row first
     */
    public boolean update(Endpoint e) {
        return jdbc.update(
                        "UPDATE webhook_endpoints SET url = ?, description = ?, enabled_events = ?,"
                            + " status = ?, disabled_reason = ?, secret_ciphertext = ?,"
                            + " secret_key_id = ?, previous_ciphertext = ?, previous_key_id = ?,"
                            + " previous_expires_at = ?, failing_since = ?, updated_at = ?, version"
                            + " = version + 1 WHERE id = ? AND merchant_id = ? AND version = ?",
                        e.url(),
                        e.description(),
                        json.writeValueAsString(e.enabledEvents()),
                        e.status().name(),
                        e.disabledReason() == null ? null : e.disabledReason().name(),
                        e.secretCiphertext(),
                        e.secretKeyId(),
                        e.previousCiphertext(),
                        e.previousKeyId(),
                        ts(e.previousExpiresAt()),
                        ts(e.failingSince()),
                        ts(e.updatedAt()),
                        bytes(e.id()),
                        bytes(e.merchantId()),
                        e.version())
                == 1;
    }

    private Endpoint map(ResultSet rs, int row) throws SQLException {
        String reason = rs.getString("disabled_reason");
        return new Endpoint(
                uuid(rs.getBytes("id")),
                uuid(rs.getBytes("merchant_id")),
                rs.getBoolean("livemode"),
                rs.getString("url"),
                rs.getString("description"),
                json.readValue(rs.getString("enabled_events"), STRINGS),
                Status.valueOf(rs.getString("status")),
                reason == null ? null : DisabledReason.valueOf(reason),
                rs.getBytes("secret_ciphertext"),
                rs.getString("secret_key_id"),
                rs.getBytes("previous_ciphertext"),
                rs.getString("previous_key_id"),
                instant(rs.getTimestamp("previous_expires_at")),
                instant(rs.getTimestamp("failing_since")),
                instant(rs.getTimestamp("created_at")),
                instant(rs.getTimestamp("updated_at")),
                rs.getInt("version"));
    }

    private static Timestamp ts(Instant i) {
        return i == null ? null : Timestamp.from(i);
    }

    private static Instant instant(Timestamp t) {
        return t == null ? null : t.toInstant();
    }
}
