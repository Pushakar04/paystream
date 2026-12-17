package com.paystream.authorization.application;

import com.paystream.authorization.acquirer.AcquirerOutcome;
import com.paystream.common.id.IdPrefix;
import com.paystream.common.id.PublicIds;
import com.paystream.common.id.UuidV7;
import com.paystream.events.authorization.AcquirerOperation;
import com.paystream.events.authorization.Via;
import java.nio.ByteBuffer;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * {@code authorization_attempts}, in plain JDBC. All timestamps come from the database clock
 * ({@code NOW(6)}), like the outbox, so the NOT_FOUND age rule doesn't depend on which instance's
 * clock is right.
 */
public class AttemptRepository {

    private static final String COLUMNS =
            "acquirer_request_id, operation, amount, currency, status, outcome_code, result_amount,"
                + " acquirer_reference, authorization_code, card_brand, card_last4, resolved_via,"
                + " TIMESTAMPDIFF(MICROSECOND, first_sent_at, NOW(6)) AS age_us";

    private final JdbcTemplate jdbc;

    public AttemptRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * TX1. {@code false} if the request id already has a row: then the caller must not POST. A
     * concurrent insert of the same id waits for the other transaction (InnoDB unique check).
     */
    public boolean insertPending(NewAttempt a) {
        try {
            jdbc.update(
                    "INSERT INTO authorization_attempts (id, acquirer_request_id, payment_id,"
                            + " merchant_id, operation, amount, currency, status, first_sent_at,"
                            + " created_at, updated_at)"
                            + " VALUES (?, ?, ?, ?, ?, ?, ?, 'PENDING', NOW(6), NOW(6), NOW(6))",
                    bytes(UuidV7.next()),
                    a.acquirerRequestId(),
                    bytes(PublicIds.decode(IdPrefix.PAYMENT, a.paymentId())),
                    bytes(PublicIds.decode(IdPrefix.MERCHANT, a.merchantId())),
                    a.operation().name(),
                    a.amount(),
                    a.currency());
            return true;
        } catch (DuplicateKeyException existing) {
            return false;
        }
    }

    public Optional<Attempt> find(String acquirerRequestId) {
        return one(
                "SELECT " + COLUMNS + " FROM authorization_attempts WHERE acquirer_request_id = ?",
                acquirerRequestId);
    }

    /** TX2: locks the row, so two instances finishing the same attempt take turns. */
    public Optional<Attempt> findForUpdate(String acquirerRequestId) {
        return one(
                "SELECT "
                        + COLUMNS
                        + " FROM authorization_attempts WHERE acquirer_request_id = ? FOR UPDATE",
                acquirerRequestId);
    }

    /**
     * TX2. Records an outcome on a row that isn't final yet (the WHERE clause makes "a final status
     * never changes" hold even if a caller forgets to check).
     *
     * @return rows changed: 0 if the row was already final
     */
    public int recordOutcome(String acquirerRequestId, AcquirerOutcome outcome, Via via) {
        Row r = Row.of(outcome);
        boolean isFinal = r.status().isFinal();
        return jdbc.update(
                "UPDATE authorization_attempts SET status = ?, outcome_code = ?, result_amount = ?,"
                        + " acquirer_reference = ?, authorization_code = ?, card_brand = ?,"
                        + " card_last4 = ?, resolved_via = ?,"
                        + " completed_at = IF(?, NOW(6), NULL), updated_at = NOW(6),"
                        + " version = version + 1"
                        + " WHERE acquirer_request_id = ? AND status IN ('PENDING', 'UNKNOWN')",
                r.status().name(),
                r.code(),
                r.amount(),
                r.reference(),
                r.authorizationCode(),
                r.brand(),
                r.last4(),
                isFinal ? via.name() : null,
                isFinal,
                acquirerRequestId);
    }

    /** The columns an outcome sets. */
    private record Row(
            AttemptStatus status,
            String code,
            Long amount,
            String reference,
            String authorizationCode,
            String brand,
            String last4) {

        static Row of(AcquirerOutcome outcome) {
            return switch (outcome) {
                case AcquirerOutcome.Approved a ->
                        new Row(
                                AttemptStatus.SUCCEEDED,
                                null,
                                a.amount(),
                                a.acquirerReference(),
                                a.authorizationCode(),
                                a.brand().name().toLowerCase(Locale.ROOT),
                                a.last4());
                case AcquirerOutcome.Captured c ->
                        new Row(
                                AttemptStatus.SUCCEEDED,
                                null,
                                c.amount(),
                                c.acquirerReference(),
                                null,
                                null,
                                null);
                case AcquirerOutcome.Refunded r ->
                        new Row(
                                AttemptStatus.SUCCEEDED,
                                null,
                                r.amount(),
                                r.acquirerReference(),
                                null,
                                null,
                                null);
                case AcquirerOutcome.Voided v ->
                        new Row(AttemptStatus.SUCCEEDED, null, null, null, null, null, null);
                case AcquirerOutcome.Declined d ->
                        new Row(AttemptStatus.DECLINED, d.code(), null, null, null, null, null);
                case AcquirerOutcome.Failed f ->
                        new Row(AttemptStatus.FAILED, wire(f.code()), null, null, null, null, null);
                case AcquirerOutcome.Unknown u ->
                        new Row(
                                AttemptStatus.UNKNOWN,
                                wire(u.reason()),
                                null,
                                null,
                                null,
                                null,
                                null);
                case AcquirerOutcome.NotFound n ->
                        throw new IllegalArgumentException(
                                "NOT_FOUND is resolved by the age rule before it is recorded");
            };
        }
    }

    /**
     * Enum constant names are the upper-case wire values ({@code ACQUIRER_5XX} ↔ {@code
     * acquirer_5xx}).
     */
    static String wire(Enum<?> value) {
        return value.name().toLowerCase(Locale.ROOT);
    }

    private Optional<Attempt> one(String sql, String acquirerRequestId) {
        List<Attempt> rows = jdbc.query(sql, AttemptRepository::map, acquirerRequestId);
        return rows.stream().findFirst();
    }

    private static Attempt map(ResultSet rs, int row) throws SQLException {
        String via = rs.getString("resolved_via");
        return new Attempt(
                rs.getString("acquirer_request_id"),
                AcquirerOperation.valueOf(rs.getString("operation")),
                rs.getObject("amount", Long.class),
                rs.getString("currency"),
                AttemptStatus.valueOf(rs.getString("status")),
                rs.getString("outcome_code"),
                rs.getObject("result_amount", Long.class),
                rs.getString("acquirer_reference"),
                rs.getString("authorization_code"),
                rs.getString("card_brand"),
                rs.getString("card_last4"),
                via == null ? null : Via.valueOf(via),
                Duration.ofNanos(rs.getLong("age_us") * 1000));
    }

    static byte[] bytes(UUID uuid) {
        return ByteBuffer.allocate(16)
                .putLong(uuid.getMostSignificantBits())
                .putLong(uuid.getLeastSignificantBits())
                .array();
    }
}
