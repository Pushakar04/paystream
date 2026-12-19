package com.paystream.reporting.projection;

import static com.paystream.reporting.infrastructure.Binary.bytes;
import static com.paystream.reporting.infrastructure.Binary.uuid;

import com.paystream.events.EventEnvelope;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Optional;
import java.util.regex.Pattern;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Writes what {@link Projector} decides into a pair of tables: the live ones, or (12c) the shadow
 * tables of a rebuild. Runs inside the caller's transaction.
 *
 * <p>Concurrency: payment events and ledger events of one payment arrive on different topics, so
 * two consumer threads can apply to the same row at once. The row is created if missing with {@code
 * INSERT ... ON DUPLICATE KEY UPDATE}: on an existing row InnoDB takes an <b>exclusive</b> lock
 * even though nothing changes, and on a concurrent insert of the same key it waits instead of
 * failing. The row is then read ({@code FOR UPDATE} says so explicitly; the upsert already holds
 * the lock), merged in Java and written back: the second thread waits for the first's commit and
 * merges onto its result. A deadlock between them is a temporary failure, and the consumer retries
 * it (Phase 11c). {@code ProjectionIT.concurrentEventsForOnePaymentLoseNoUpdate} loses updates as
 * soon as neither lock is taken (phase-12 §12.4).
 */
public class ProjectionStore {

    private static final Pattern TABLE = Pattern.compile("^[a-z0-9_]{1,64}$");

    private final JdbcTemplate jdbc;
    private final String rows;
    private final String stats;

    /**
     * @param rowsTable {@code payment_read_model} or a table of the same shape
     * @param statsTable {@code merchant_stats_15m} or a table of the same shape
     */
    public ProjectionStore(JdbcTemplate jdbc, String rowsTable, String statsTable) {
        if (!TABLE.matcher(rowsTable).matches() || !TABLE.matcher(statsTable).matches()) {
            throw new IllegalArgumentException("not a table name");
        }
        this.jdbc = jdbc;
        this.rows = rowsTable;
        this.stats = statsTable;
    }

    /** Applies one event to both tables. The caller guarantees it is applied once (the archive). */
    public void project(EventEnvelope e) {
        PaymentRow current = lockRow(e);
        update(Projector.apply(current, e));
        Projector.stats(e).ifPresent(this::add);
    }

    private PaymentRow lockRow(EventEnvelope e) {
        byte[] id = bytes(Projector.paymentId(e));
        jdbc.update(
                "INSERT INTO "
                        + rows
                        + " (payment_id, merchant_id, livemode, last_event_at) VALUES (?, ?, ?, ?)"
                        + " ON DUPLICATE KEY UPDATE payment_id = payment_id",
                id,
                bytes(Projector.merchantId(e)),
                Boolean.TRUE.equals(e.livemode()),
                Timestamp.from(e.occurredAt()));
        return jdbc.queryForObject(
                "SELECT * FROM " + rows + " WHERE payment_id = ? FOR UPDATE",
                (rs, n) -> row(rs),
                id);
    }

    private void update(PaymentRow r) {
        jdbc.update(
                "UPDATE "
                        + rows
                        + " SET status = ?, status_version = ?, amount = ?, currency = ?,"
                        + " capture_method = ?, payment_method_type = ?, amount_authorized = ?,"
                        + " amount_captured = ?, amount_refunded = ?, fee_amount = ?,"
                        + " net_amount = ?, card_brand = ?, card_last4 = ?, failure_code = ?,"
                        + " failure_version = ?, created_at = ?, authorized_at = ?,"
                        + " captured_at = ?, last_event_at = ? WHERE payment_id = ?",
                r.status(),
                r.statusVersion(),
                r.amount(),
                r.currency(),
                r.captureMethod(),
                r.paymentMethodType(),
                r.amountAuthorized(),
                r.amountCaptured(),
                r.amountRefunded(),
                r.feeAmount(),
                r.netAmount(),
                r.cardBrand(),
                r.cardLast4(),
                r.failureCode(),
                r.failureVersion(),
                timestamp(r.createdAt()),
                timestamp(r.authorizedAt()),
                timestamp(r.capturedAt()),
                timestamp(r.lastEventAt()),
                bytes(r.paymentId()));
    }

    private void add(StatsDelta d) {
        jdbc.update(
                "INSERT INTO "
                        + stats
                        + " (merchant_id, livemode, currency, bucket_start, created_count,"
                        + " authorized_count, declined_count, failed_count, captured_count,"
                        + " captured_amount, refunded_count, refunded_amount, fee_amount)"
                        + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) AS n"
                        + " ON DUPLICATE KEY UPDATE"
                        + " created_count = "
                        + stats
                        + ".created_count + n.created_count,"
                        + " authorized_count = "
                        + stats
                        + ".authorized_count + n.authorized_count,"
                        + " declined_count = "
                        + stats
                        + ".declined_count + n.declined_count,"
                        + " failed_count = "
                        + stats
                        + ".failed_count + n.failed_count,"
                        + " captured_count = "
                        + stats
                        + ".captured_count + n.captured_count,"
                        + " captured_amount = "
                        + stats
                        + ".captured_amount + n.captured_amount,"
                        + " refunded_count = "
                        + stats
                        + ".refunded_count + n.refunded_count,"
                        + " refunded_amount = "
                        + stats
                        + ".refunded_amount + n.refunded_amount,"
                        + " fee_amount = "
                        + stats
                        + ".fee_amount + n.fee_amount",
                bytes(d.merchantId()),
                d.livemode(),
                d.currency(),
                Timestamp.from(d.bucketStart()),
                d.createdCount(),
                d.authorizedCount(),
                d.declinedCount(),
                d.failedCount(),
                d.capturedCount(),
                d.capturedAmount(),
                d.refundedCount(),
                d.refundedAmount(),
                d.feeAmount());
    }

    /** Reads a row of the payment table (also used by tests and, in 12b, by the history query). */
    public static PaymentRow row(ResultSet rs) throws SQLException {
        return new PaymentRow(
                uuid(rs.getBytes("payment_id")),
                uuid(rs.getBytes("merchant_id")),
                rs.getBoolean("livemode"),
                rs.getString("status"),
                nullableLong(rs, "status_version"),
                nullableLong(rs, "amount"),
                rs.getString("currency"),
                rs.getString("capture_method"),
                rs.getString("payment_method_type"),
                rs.getLong("amount_authorized"),
                rs.getLong("amount_captured"),
                rs.getLong("amount_refunded"),
                rs.getLong("fee_amount"),
                rs.getLong("net_amount"),
                rs.getString("card_brand"),
                rs.getString("card_last4"),
                rs.getString("failure_code"),
                nullableLong(rs, "failure_version"),
                instant(rs.getTimestamp("created_at")),
                instant(rs.getTimestamp("authorized_at")),
                instant(rs.getTimestamp("captured_at")),
                instant(rs.getTimestamp("last_event_at")));
    }

    private static Long nullableLong(ResultSet rs, String column) throws SQLException {
        long value = rs.getLong(column);
        return rs.wasNull() ? null : value;
    }

    private static Instant instant(Timestamp t) {
        return Optional.ofNullable(t).map(Timestamp::toInstant).orElse(null);
    }

    private static Timestamp timestamp(Instant i) {
        return i == null ? null : Timestamp.from(i);
    }
}
