package com.paystream.notification.infrastructure;

import static com.paystream.notification.infrastructure.Binary.bytes;
import static com.paystream.notification.infrastructure.Binary.uuid;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/**
 * {@code webhook_events}, {@code webhook_deliveries}, {@code webhook_delivery_attempts} (design §4,
 * §2.5). Every time comparison uses the {@code now} the caller passes (the application clock), not
 * the database clock, so tests can drive the schedule with a controllable clock.
 *
 * <p>Methods that change several rows expect to run in the caller's transaction.
 */
@Repository
public class DeliveryStore {

    /** An endpoint that should receive a new event. */
    public record Subscriber(UUID endpointId, List<String> enabledEvents) {}

    /** A delivery this scheduler owns until its lease ends; {@code attempt} is its number. */
    public record Claimed(UUID deliveryId, int attempt) {}

    /** Everything a worker needs for one attempt, read after the claim. */
    public record Job(
            UUID deliveryId,
            int attempt,
            UUID eventId,
            String eventType,
            Instant eventCreatedAt,
            byte[] body,
            UUID endpointId,
            String endpointStatus,
            String url,
            boolean livemode,
            byte[] secretCiphertext,
            String secretKeyId,
            byte[] previousCiphertext,
            String previousKeyId,
            Instant previousExpiresAt,
            boolean redelivery) {}

    /** An expired lease found by the claim: the attempt whose result never came back. */
    public record LostAttempt(
            UUID deliveryId, int attempt, Instant leaseUntil, boolean redelivery) {}

    /** The result of one attempt. {@code nextAttemptAt} set = PENDING again; dead set = DEAD. */
    public record Result(
            UUID deliveryId,
            int attempt,
            Instant startedAt,
            long durationMs,
            Integer statusCode,
            String errorKind,
            Instant nextAttemptAt,
            String deadReason,
            boolean redelivery,
            Instant now) {

        boolean succeeded() {
            return errorKind == null;
        }
    }

    private static final TypeReference<List<String>> STRINGS = new TypeReference<>() {};

    private final JdbcTemplate jdbc;
    private final JsonMapper json = JsonMapper.builder().build();

    public DeliveryStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    // --- fan-out -----------------------------------------------------------------------------

    public List<Subscriber> enabledEndpoints(UUID merchantId, boolean livemode) {
        return jdbc.query(
                "SELECT id, enabled_events FROM webhook_endpoints"
                        + " WHERE merchant_id = ? AND livemode = ? AND status = 'ENABLED'",
                (rs, i) ->
                        new Subscriber(
                                uuid(rs.getBytes("id")),
                                json.readValue(rs.getString("enabled_events"), STRINGS)),
                bytes(merchantId),
                livemode);
    }

    public void insertEvent(
            UUID id,
            UUID merchantId,
            boolean livemode,
            String type,
            String objectId,
            byte[] body,
            Instant createdAt,
            Instant receivedAt) {
        jdbc.update(
                "INSERT INTO webhook_events (id, merchant_id, livemode, type, object_id, body,"
                        + " created_at, received_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
                bytes(id),
                bytes(merchantId),
                livemode,
                type,
                objectId,
                body,
                Timestamp.from(createdAt),
                Timestamp.from(receivedAt));
    }

    /** One PENDING delivery per endpoint, due at once. */
    public void insertDeliveries(
            UUID eventId, List<UUID> deliveryIds, List<UUID> endpointIds, Instant now) {
        List<Object[]> rows = new ArrayList<>();
        for (int i = 0; i < endpointIds.size(); i++) {
            rows.add(
                    new Object[] {
                        bytes(deliveryIds.get(i)),
                        bytes(eventId),
                        bytes(endpointIds.get(i)),
                        Timestamp.from(now),
                        Timestamp.from(now)
                    });
        }
        jdbc.batchUpdate(
                "INSERT INTO webhook_deliveries (id, event_id, endpoint_id, status, attempts,"
                        + " next_attempt_at, created_at) VALUES (?, ?, ?, 'PENDING', 0, ?, ?)",
                rows);
    }

    // --- the claim (§2.5) --------------------------------------------------------------------

    /**
     * Leases whose holder never reported back: locked here, decided by the caller in the same
     * transaction (re-claim or DEAD).
     */
    public List<LostAttempt> lockExpiredLeases(Instant now, int limit) {
        return jdbc.query(
                "SELECT id, attempts, lease_until, redelivery FROM webhook_deliveries"
                        + " WHERE status = 'IN_FLIGHT' AND lease_until <= ?"
                        + " ORDER BY lease_until LIMIT ? FOR UPDATE SKIP LOCKED",
                (rs, i) ->
                        new LostAttempt(
                                uuid(rs.getBytes("id")),
                                rs.getInt("attempts"),
                                rs.getTimestamp("lease_until").toInstant(),
                                rs.getBoolean("redelivery")),
                Timestamp.from(now),
                limit);
    }

    /**
     * Due PENDING deliveries, oldest due first, skipping rows another scheduler has locked. Each
     * comes back as the claim it will become ({@code attempt} = attempts so far + 1).
     */
    public List<Claimed> lockDue(Instant now, int limit) {
        return jdbc.query(
                "SELECT id, attempts FROM webhook_deliveries"
                        + " WHERE status = 'PENDING' AND next_attempt_at <= ?"
                        + " ORDER BY next_attempt_at LIMIT ? FOR UPDATE SKIP LOCKED",
                (rs, i) -> new Claimed(uuid(rs.getBytes("id")), rs.getInt("attempts") + 1),
                Timestamp.from(now),
                limit);
    }

    /** IN_FLIGHT until {@code now + lease}, as {@code claim.attempt()}. The row must be locked. */
    public void lease(Claimed claim, Instant now, Duration lease) {
        jdbc.update(
                "UPDATE webhook_deliveries SET status = 'IN_FLIGHT', next_attempt_at = NULL,"
                        + " lease_until = ?, attempts = ? WHERE id = ?",
                Timestamp.from(now.plus(lease)),
                claim.attempt(),
                bytes(claim.deliveryId()));
    }

    /** The attempt row for an attempt whose result was lost (worker crash, §6.3). */
    public void recordLost(LostAttempt lost, Duration lease) {
        jdbc.update(
                "INSERT IGNORE INTO webhook_delivery_attempts (delivery_id, attempt, redelivery,"
                        + " started_at, duration_ms, status_code, error_kind)"
                        + " VALUES (?, ?, ?, ?, ?, NULL, 'lease_expired')",
                bytes(lost.deliveryId()),
                lost.attempt(),
                lost.redelivery(),
                Timestamp.from(lost.leaseUntil().minus(lease)),
                lease.toMillis());
    }

    /** DEAD without another attempt. The row must be locked. */
    public void dead(UUID deliveryId, String reason, Instant now) {
        jdbc.update(
                "UPDATE webhook_deliveries SET status = 'DEAD', dead_reason = ?,"
                        + " next_attempt_at = NULL, lease_until = NULL, completed_at = ?,"
                        + " redelivery = FALSE"
                        + " WHERE id = ?",
                reason,
                Timestamp.from(now),
                bytes(deliveryId));
    }

    /**
     * Gives a claim back without spending its attempt (the host's concurrency limit was full,
     * §2.8). Guarded like a result: nothing happens if the claim is no longer ours.
     */
    public boolean unclaim(Claimed claimed, Instant now) {
        return jdbc.update(
                        "UPDATE webhook_deliveries SET status = 'PENDING', next_attempt_at = ?,"
                                + " lease_until = NULL, attempts = attempts - 1"
                                + " WHERE id = ? AND status = 'IN_FLIGHT' AND attempts = ?",
                        Timestamp.from(now),
                        bytes(claimed.deliveryId()),
                        claimed.attempt())
                == 1;
    }

    /**
     * A merchant's redelivery (§2.9): a finished delivery (SUCCEEDED or DEAD) is due now, as one
     * extra attempt. Guarded by the status, so two concurrent redeliveries make one attempt.
     *
     * @return false if the delivery isn't finished (PENDING or IN_FLIGHT)
     */
    public boolean redeliver(UUID deliveryId, Instant now) {
        return jdbc.update(
                        "UPDATE webhook_deliveries SET status = 'PENDING', next_attempt_at = ?,"
                                + " dead_reason = NULL, completed_at = NULL, redelivery = TRUE"
                                + " WHERE id = ? AND status IN ('SUCCEEDED', 'DEAD')",
                        Timestamp.from(now),
                        bytes(deliveryId))
                == 1;
    }

    // --- the worker --------------------------------------------------------------------------

    public Optional<Job> job(Claimed claimed) {
        return jdbc
                .query(
                        "SELECT d.id, d.attempts, d.redelivery, ev.id AS event_id, ev.type,"
                            + " ev.created_at, ev.body, e.id AS endpoint_id, e.status, e.url,"
                            + " e.livemode, e.secret_ciphertext, e.secret_key_id,"
                            + " e.previous_ciphertext, e.previous_key_id, e.previous_expires_at"
                            + " FROM webhook_deliveries d JOIN webhook_events ev ON ev.id ="
                            + " d.event_id JOIN webhook_endpoints e ON e.id = d.endpoint_id WHERE"
                            + " d.id = ? AND d.status = 'IN_FLIGHT' AND d.attempts = ?",
                        (rs, i) -> {
                            Timestamp prev = rs.getTimestamp("previous_expires_at");
                            return new Job(
                                    uuid(rs.getBytes("id")),
                                    rs.getInt("attempts"),
                                    uuid(rs.getBytes("event_id")),
                                    rs.getString("type"),
                                    rs.getTimestamp("created_at").toInstant(),
                                    rs.getBytes("body"),
                                    uuid(rs.getBytes("endpoint_id")),
                                    rs.getString("status"),
                                    rs.getString("url"),
                                    rs.getBoolean("livemode"),
                                    rs.getBytes("secret_ciphertext"),
                                    rs.getString("secret_key_id"),
                                    rs.getBytes("previous_ciphertext"),
                                    rs.getString("previous_key_id"),
                                    prev == null ? null : prev.toInstant(),
                                    rs.getBoolean("redelivery"));
                        },
                        bytes(claimed.deliveryId()),
                        claimed.attempt())
                .stream()
                .findFirst();
    }

    /**
     * Records one attempt, <b>only if this claim is still the current one</b> ({@code attempts =
     * :n} and IN_FLIGHT, §2.5): a worker whose lease expired and whose row was re-sent can't
     * overwrite the newer attempt's result.
     *
     * @return false for a stale result (nothing written)
     */
    public boolean record(Result r) {
        String status =
                r.deadReason() != null
                        ? "DEAD"
                        : r.nextAttemptAt() != null ? "PENDING" : "SUCCEEDED";
        boolean done = !status.equals("PENDING");
        int updated =
                jdbc.update(
                        "UPDATE webhook_deliveries SET status = ?, next_attempt_at = ?,"
                                + " lease_until = NULL, dead_reason = ?, completed_at = ?,"
                                + " redelivery = FALSE"
                                + " WHERE id = ? AND status = 'IN_FLIGHT' AND attempts = ?",
                        status,
                        r.nextAttemptAt() == null ? null : Timestamp.from(r.nextAttemptAt()),
                        r.deadReason(),
                        done ? Timestamp.from(r.now()) : null,
                        bytes(r.deliveryId()),
                        r.attempt());
        if (updated == 0) {
            return false;
        }
        jdbc.update(
                "INSERT INTO webhook_delivery_attempts (delivery_id, attempt, redelivery,"
                    + " started_at, duration_ms, status_code, error_kind) VALUES (?, ?, ?, ?, ?, ?,"
                    + " ?)",
                bytes(r.deliveryId()),
                r.attempt(),
                r.redelivery(),
                Timestamp.from(r.startedAt()),
                (int) Math.min(Integer.MAX_VALUE, Math.max(0, r.durationMs())),
                r.statusCode(),
                r.errorKind());
        return true;
    }

    /** A 2xx: the endpoint works, the auto-disable clock stops. */
    public void endpointSucceeded(UUID endpointId) {
        jdbc.update(
                "UPDATE webhook_endpoints SET failing_since = NULL"
                        + " WHERE id = ? AND failing_since IS NOT NULL",
                bytes(endpointId));
    }

    /** The first failure after a success starts the auto-disable clock (§2.9). */
    public void endpointFailed(UUID endpointId, Instant at) {
        jdbc.update(
                "UPDATE webhook_endpoints SET failing_since = ?"
                        + " WHERE id = ? AND failing_since IS NULL",
                Timestamp.from(at),
                bytes(endpointId));
    }

    // --- auto-disable (§2.9) -----------------------------------------------------------------

    /**
     * Disables ENABLED endpoints that have failed continuously since before {@code cutoff}. Bumps
     * the version (a status change: a merchant's concurrent PATCH must see it).
     *
     * @return the endpoints disabled now
     */
    public List<UUID> disableFailing(Instant cutoff, Instant now) {
        List<UUID> candidates =
                jdbc.query(
                        "SELECT id FROM webhook_endpoints"
                                + " WHERE status = 'ENABLED' AND failing_since <= ?",
                        (rs, i) -> uuid(rs.getBytes("id")),
                        Timestamp.from(cutoff));
        List<UUID> disabled = new ArrayList<>();
        for (UUID id : candidates) {
            int n =
                    jdbc.update(
                            "UPDATE webhook_endpoints SET status = 'DISABLED',"
                                    + " disabled_reason = 'FAILING', updated_at = ?,"
                                    + " version = version + 1"
                                    + " WHERE id = ? AND status = 'ENABLED' AND failing_since <= ?",
                            Timestamp.from(now),
                            bytes(id),
                            Timestamp.from(cutoff));
            if (n == 1) {
                disabled.add(id);
            }
        }
        return disabled;
    }
}
