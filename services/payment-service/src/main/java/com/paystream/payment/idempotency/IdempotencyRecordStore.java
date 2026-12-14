package com.paystream.payment.idempotency;

import java.nio.ByteBuffer;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/**
 * {@code idempotency_records} through plain SQL. Not a JPA entity on purpose: the row is
 * insert-only, and Spring Data's {@code save()} on an entity with an assigned key would {@code
 * merge}, i.e. SELECT and then UPDATE an existing row, which is the one thing this table must never
 * do. An {@code INSERT} that fails on the primary key is exactly the guarantee we want.
 *
 * <p>{@link JdbcClient} joins the surrounding JPA transaction (same connection), so the record
 * commits or rolls back together with the business rows.
 */
@Repository
public class IdempotencyRecordStore {

    /** A committed record: the fingerprint it was created with, and its response. */
    public record Found(String fingerprint, StoredResponse response) {}

    private final JdbcClient jdbc;

    public IdempotencyRecordStore(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public Optional<Found> find(IdempotencyScope scope) {
        return jdbc.sql(
                        """
                        SELECT request_fingerprint, response_status, response_body,
                               resource_type, resource_id
                          FROM idempotency_records
                         WHERE merchant_id = ? AND livemode = ? AND idempotency_key = ?
                        """)
                .params(bytes(scope.merchantId()), scope.livemode(), scope.key())
                .query((rs, n) ->
                        new Found(
                                rs.getString("request_fingerprint"),
                                new StoredResponse(
                                        rs.getInt("response_status"),
                                        rs.getString("response_body"),
                                        rs.getString("resource_type"),
                                        uuid(rs.getBytes("resource_id")))))
                .optional();
    }

    /**
     * Must run inside the business transaction. Throws {@code DuplicateKeyException} if another
     * transaction already committed this scope; if that transaction is still open, this call waits
     * for it first (InnoDB checks uniqueness against uncommitted rows too).
     */
    public void insert(
            IdempotencyScope scope,
            IdempotentCall call,
            StoredResponse response,
            Instant now,
            Instant expiresAt) {
        jdbc.sql(
                        """
                        INSERT INTO idempotency_records
                          (merchant_id, livemode, idempotency_key, request_method, request_path,
                           request_fingerprint, resource_type, resource_id, response_status,
                           response_body, created_at, expires_at)
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                        """)
                .params(
                        bytes(scope.merchantId()),
                        scope.livemode(),
                        scope.key(),
                        call.method(),
                        call.path(),
                        call.fingerprint(),
                        response.resourceType(),
                        bytes(response.resourceId()),
                        response.status(),
                        response.body(),
                        utc(now),
                        utc(expiresAt))
                .update();
    }

    /**
     * Deletes up to {@code limit} records that expired before {@code now}, oldest first, via {@code
     * idx_idem_expires}. A short statement: it never holds locks on more than one batch.
     */
    public int deleteExpired(Instant now, int limit) {
        return jdbc.sql(
                        "DELETE FROM idempotency_records WHERE expires_at < ?"
                                + " ORDER BY expires_at LIMIT ?")
                .params(utc(now), limit)
                .update();
    }

    private static LocalDateTime utc(Instant instant) {
        return LocalDateTime.ofInstant(instant, ZoneOffset.UTC);
    }

    static byte[] bytes(UUID id) {
        return ByteBuffer.allocate(16)
                .putLong(id.getMostSignificantBits())
                .putLong(id.getLeastSignificantBits())
                .array();
    }

    static UUID uuid(byte[] b) {
        ByteBuffer buffer = ByteBuffer.wrap(b);
        return new UUID(buffer.getLong(), buffer.getLong());
    }
}
