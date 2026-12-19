package com.paystream.reporting.query;

import static com.paystream.reporting.infrastructure.Binary.bytes;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * Reads {@code merchant_stats_15m}. The primary key {@code (merchant_id, livemode, currency,
 * bucket_start)} serves the query: a range on {@code bucket_start} per currency. 93 days are at
 * most 93 × 96 = 8,928 buckets per currency, added up in {@link SummaryReport}.
 */
@Repository
public class StatsStore {

    /** One 15-minute bucket (UTC). */
    public record Bucket(
            String currency,
            Instant start,
            long created,
            long authorized,
            long declined,
            long failed,
            long captured,
            long capturedAmount,
            long refunded,
            long refundedAmount,
            long feeAmount) {}

    private final JdbcTemplate jdbc;

    public StatsStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** Buckets starting in {@code [from, to)}. */
    public List<Bucket> buckets(UUID merchantId, boolean livemode, Instant from, Instant to) {
        return jdbc.query(
                "SELECT currency, bucket_start, created_count, authorized_count, declined_count,"
                        + " failed_count, captured_count, captured_amount, refunded_count,"
                        + " refunded_amount, fee_amount FROM merchant_stats_15m"
                        + " WHERE merchant_id = ? AND livemode = ?"
                        + " AND bucket_start >= ? AND bucket_start < ?",
                (rs, n) ->
                        new Bucket(
                                rs.getString("currency"),
                                rs.getTimestamp("bucket_start").toInstant(),
                                rs.getLong("created_count"),
                                rs.getLong("authorized_count"),
                                rs.getLong("declined_count"),
                                rs.getLong("failed_count"),
                                rs.getLong("captured_count"),
                                rs.getLong("captured_amount"),
                                rs.getLong("refunded_count"),
                                rs.getLong("refunded_amount"),
                                rs.getLong("fee_amount")),
                bytes(merchantId),
                livemode,
                Timestamp.from(from),
                Timestamp.from(to));
    }
}
