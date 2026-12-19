package com.paystream.reporting.query;

import static com.paystream.reporting.infrastructure.Binary.bytes;

import com.paystream.reporting.projection.PaymentRow;
import com.paystream.reporting.projection.ProjectionStore;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * The payment list's SQL (phase-12 §4, P12-12): keyset pagination, newest first.
 *
 * <p>Equality columns first, then the sort: {@code idx_prm_list (merchant_id, livemode, created_at
 * DESC, payment_id DESC)}, or {@code idx_prm_status} with a status filter. MySQL then reads the
 * index in order and stops after {@code limit + 1} rows: no OFFSET (which reads and throws away
 * every earlier row, and skips or repeats rows when payments arrive while paging) and no filesort.
 * {@code PaymentListIT} checks the plan with {@code EXPLAIN}.
 *
 * <p>Why {@code FORCE INDEX}: without a status filter, both indexes match the equality prefix
 * {@code (merchant_id, livemode)} equally well, and MySQL 8.4 picked {@code idx_prm_status}, whose
 * next column is {@code status}, not {@code created_at}: it then read every row of the merchant and
 * sorted them ({@code Using filesort}), the very plan keyset pagination exists to avoid. The
 * optimizer's choice depends on statistics that change with the data, so the query names the index
 * that matches the filters, and the test fails if the plan ever sorts.
 *
 * <p>The page boundary is a row comparison {@code (created_at, payment_id) < (?, ?)}: ties on
 * {@code created_at} are broken by {@code payment_id}, so no row falls between two pages.
 *
 * <p>Stubs (only a ledger event so far, {@code created_at} NULL) are not listed: a payment appears
 * once its {@code payment.created} has been projected (§2.8).
 */
@Repository
public class PaymentListStore {

    /** What to list; {@code null} fields don't filter. */
    public record Criteria(
            UUID merchantId,
            boolean livemode,
            String status,
            String currency,
            Instant createdGte,
            Instant createdLt,
            Cursor after,
            int limit) {}

    /** The last row of the previous page. */
    public record Cursor(Instant createdAt, UUID paymentId) {}

    /** Every column {@link ProjectionStore#row} reads; named, not {@code *} (blueprint §13). */
    static final String COLUMNS =
            "payment_id, merchant_id, livemode, status, status_version, amount, currency,"
                    + " capture_method, payment_method_type, amount_authorized, amount_captured,"
                    + " amount_refunded, fee_amount, net_amount, card_brand, card_last4,"
                    + " failure_code, failure_version, created_at, authorized_at, captured_at,"
                    + " last_event_at";

    private final JdbcTemplate jdbc;

    public PaymentListStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** At most {@code limit} rows, newest first. */
    public List<PaymentRow> list(Criteria c) {
        List<Object> args = new ArrayList<>();
        String sql = sql(c, args);
        return jdbc.query(sql, (rs, n) -> ProjectionStore.row(rs), args.toArray());
    }

    /** The SQL and its arguments (also for {@code EXPLAIN} in tests). */
    public static String sql(Criteria c, List<Object> args) {
        // The index is named, not left to the optimizer: see the class comment.
        StringBuilder sql =
                new StringBuilder("SELECT " + COLUMNS + " FROM payment_read_model FORCE INDEX (")
                        .append(c.status() == null ? "idx_prm_list" : "idx_prm_status")
                        .append(") WHERE merchant_id = ? AND livemode = ?");
        args.add(bytes(c.merchantId()));
        args.add(c.livemode());
        if (c.status() != null) {
            sql.append(" AND status = ?");
            args.add(c.status());
        }
        sql.append(" AND created_at IS NOT NULL");
        if (c.currency() != null) {
            sql.append(" AND currency = ?");
            args.add(c.currency());
        }
        if (c.createdGte() != null) {
            sql.append(" AND created_at >= ?");
            args.add(Timestamp.from(c.createdGte()));
        }
        if (c.createdLt() != null) {
            sql.append(" AND created_at < ?");
            args.add(Timestamp.from(c.createdLt()));
        }
        if (c.after() != null) {
            sql.append(" AND (created_at, payment_id) < (?, ?)");
            args.add(Timestamp.from(c.after().createdAt()));
            args.add(bytes(c.after().paymentId()));
        }
        sql.append(" ORDER BY created_at DESC, payment_id DESC LIMIT ?");
        args.add(c.limit());
        return sql.toString();
    }

    /** The cursor of a listed payment of this merchant and mode; empty for anything else. */
    public Optional<Cursor> cursorOf(UUID merchantId, boolean livemode, UUID paymentId) {
        return jdbc
                .query(
                        "SELECT created_at FROM payment_read_model WHERE payment_id = ? AND"
                                + " merchant_id = ? AND livemode = ? AND created_at IS NOT NULL",
                        (rs, n) -> new Cursor(rs.getTimestamp(1).toInstant(), paymentId),
                        bytes(paymentId),
                        bytes(merchantId),
                        livemode)
                .stream()
                .findFirst();
    }
}
