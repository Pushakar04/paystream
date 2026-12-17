package com.paystream.recon.run;

import com.paystream.events.reconciliation.DiscrepancyKind;
import com.paystream.recon.infrastructure.Binary;
import com.paystream.recon.matching.Finding;
import com.paystream.recon.matching.Resolution;
import com.paystream.recon.matching.Snapshot;
import com.paystream.recon.matching.Snapshot.BankRecord;
import com.paystream.recon.matching.Snapshot.OurOperation;
import com.paystream.recon.matching.Snapshot.Outcome;
import com.paystream.recon.matching.Snapshot.RefundMovement;
import com.paystream.recon.projection.Fact.OurStatus;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.stereotype.Repository;

/** Reads a run's snapshot and writes what it concluded. Callers hold the transaction. */
@Repository
public class RunStore {

    /** A discrepancy row as a run needs it. */
    public record Existing(long id, DiscrepancyKind kind, String requestId, boolean open) {}

    /** Whose payment it is, to address an event. */
    public record Owner(UUID merchantId, boolean livemode) {}

    /**
     * A resolution not announced yet, with what the file says about its operation.
     *
     * @param owner null when no event about the payment was ever seen (can't be addressed)
     */
    public record PendingResolution(
            String requestId,
            UUID paymentId,
            String operation,
            Outcome outcome,
            Long amount,
            LocalDate businessDate,
            String currency,
            String acquirerReference,
            String authorizationCode,
            String cardBrand,
            String cardLast4,
            String declineCode,
            Owner owner) {}

    private final JdbcTemplate jdbc;

    public RunStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** Serializes runs across instances: held until the run's transaction ends. */
    public void lock() {
        jdbc.queryForObject("SELECT id FROM recon_lock WHERE id = 1 FOR UPDATE", Integer.class);
    }

    public Snapshot snapshot(LocalDate firstFile, LocalDate lastFile) {
        Map<String, BankRecord> bank = new HashMap<>();
        jdbc.query(
                "SELECT request_id, payment_id, operation, status, amount, business_date"
                        + " FROM file_records",
                rs -> {
                    bank.put(
                            rs.getString(1),
                            new BankRecord(
                                    rs.getString(1),
                                    Binary.uuid(rs.getBytes(2)),
                                    rs.getString(3),
                                    rs.getString(4),
                                    nullableLong(rs, 5),
                                    rs.getObject(6, LocalDate.class)));
                });
        Map<String, OurOperation> ours = new HashMap<>();
        jdbc.query(
                "SELECT request_id, payment_id, operation, status, amount, business_date"
                        + " FROM our_operations",
                rs -> {
                    ours.put(
                            rs.getString(1),
                            new OurOperation(
                                    rs.getString(1),
                                    Binary.uuid(rs.getBytes(2)),
                                    rs.getString(3),
                                    OurStatus.valueOf(rs.getString(4)),
                                    nullableLong(rs, 5),
                                    rs.getObject(6, LocalDate.class)));
                });
        Map<UUID, Long> captures = new HashMap<>();
        Map<String, RefundMovement> refunds = new HashMap<>();
        jdbc.query(
                "SELECT kind, reference, request_id, amount FROM money_movements",
                rs -> {
                    UUID reference = Binary.uuid(rs.getBytes(2));
                    if ("CAPTURE".equals(rs.getString(1))) {
                        captures.put(reference, rs.getLong(4));
                    } else {
                        refunds.put(rs.getString(3), new RefundMovement(reference, rs.getLong(4)));
                    }
                });
        Map<UUID, Long> capturePostings = new HashMap<>();
        Map<UUID, Long> refundPostings = new HashMap<>();
        jdbc.query(
                "SELECT entry_type, reference, amount FROM ledger_postings",
                rs -> {
                    (switch (rs.getString(1)) {
                                case "PAYMENT_CAPTURE" -> capturePostings;
                                case "PAYMENT_REFUND" -> refundPostings;
                                default -> new HashMap<UUID, Long>(); // a later entry type
                            })
                            .put(Binary.uuid(rs.getBytes(2)), rs.getLong(3));
                });
        Map<String, Outcome> resolved = new HashMap<>();
        jdbc.query(
                "SELECT request_id, outcome FROM resolutions",
                rs -> {
                    resolved.put(rs.getString(1), Outcome.valueOf(rs.getString(2)));
                });
        return new Snapshot(
                firstFile,
                lastFile,
                bank,
                ours,
                captures,
                refunds,
                capturePostings,
                refundPostings,
                resolved);
    }

    public long startRun(String trigger, LocalDate upTo, Instant now) {
        GeneratedKeyHolder key = new GeneratedKeyHolder();
        jdbc.update(
                c -> {
                    PreparedStatement ps =
                            c.prepareStatement(
                                    "INSERT INTO recon_runs (trigger_kind, up_to_date, started_at)"
                                            + " VALUES (?, ?, ?)",
                                    Statement.RETURN_GENERATED_KEYS);
                    ps.setString(1, trigger);
                    ps.setObject(2, upTo);
                    ps.setTimestamp(3, Timestamp.from(now));
                    return ps;
                },
                key);
        return key.getKey().longValue();
    }

    public void finishRun(long run, RunSummary summary, Instant now) {
        jdbc.update(
                "UPDATE recon_runs SET matched = ?, awaiting = ?, resolved = ?, opened = ?,"
                        + " closed = ?, open_after = ?, finished_at = ? WHERE id = ?",
                summary.matched(),
                summary.awaiting(),
                summary.resolved(),
                summary.opened(),
                summary.closed(),
                summary.openAfter(),
                Timestamp.from(now),
                run);
    }

    public void insertResolutions(List<Resolution> resolutions, long run, Instant now) {
        jdbc.batchUpdate(
                "INSERT INTO resolutions (request_id, payment_id, operation, outcome, amount,"
                        + " business_date, run_id, created_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
                resolutions,
                500,
                (ps, r) -> {
                    ps.setString(1, r.requestId());
                    ps.setBytes(2, Binary.bytes(r.paymentId()));
                    ps.setString(3, r.operation());
                    ps.setString(4, r.outcome().name());
                    ps.setObject(5, r.amount());
                    ps.setObject(6, r.businessDate());
                    ps.setLong(7, run);
                    ps.setTimestamp(8, Timestamp.from(now));
                });
    }

    /** Resolutions whose {@code outcome_resolved} wasn't written yet, oldest run first. */
    public List<PendingResolution> pendingResolutions() {
        return jdbc.query(
                "SELECT r.request_id, r.payment_id, r.operation, r.outcome, r.amount,"
                        + " r.business_date, f.currency, f.acquirer_reference,"
                        + " f.authorization_code, f.card_brand, f.card_last4, f.decline_code,"
                        + " p.merchant_id, p.livemode"
                        + " FROM resolutions r"
                        + " LEFT JOIN file_records f ON f.request_id = r.request_id"
                        + " LEFT JOIN payments p ON p.payment_id = r.payment_id"
                        + " WHERE r.emitted_at IS NULL ORDER BY r.run_id, r.request_id",
                (rs, n) ->
                        new PendingResolution(
                                rs.getString(1),
                                Binary.uuid(rs.getBytes(2)),
                                rs.getString(3),
                                Outcome.valueOf(rs.getString(4)),
                                nullableLong(rs, 5),
                                rs.getObject(6, LocalDate.class),
                                rs.getString(7),
                                rs.getString(8),
                                rs.getString(9),
                                rs.getString(10),
                                rs.getString(11),
                                rs.getString(12),
                                rs.getBytes(13) == null
                                        ? null
                                        : new Owner(
                                                Binary.uuid(rs.getBytes(13)), rs.getBoolean(14))));
    }

    public void resolutionAnnounced(String requestId, Instant now) {
        jdbc.update(
                "UPDATE resolutions SET emitted_at = ? WHERE request_id = ?",
                Timestamp.from(now),
                requestId);
    }

    public Map<String, Existing> discrepancies() {
        Map<String, Existing> all = new HashMap<>();
        jdbc.query(
                "SELECT id, kind, request_id, status FROM discrepancies",
                rs -> {
                    Existing e =
                            new Existing(
                                    rs.getLong(1),
                                    DiscrepancyKind.valueOf(rs.getString(2)),
                                    rs.getString(3),
                                    "OPEN".equals(rs.getString(4)));
                    all.put(key(e.kind(), e.requestId()), e);
                });
        return all;
    }

    public void open(Finding f, long run, Instant now) {
        jdbc.update(
                "INSERT INTO discrepancies (kind, request_id, payment_id, refund_id, business_date,"
                        + " bank_amount, our_amount, status, first_seen_run, last_seen_run,"
                        + " detected_at) VALUES (?, ?, ?, ?, ?, ?, ?, 'OPEN', ?, ?, ?)",
                f.kind().name(),
                f.requestId(),
                Binary.bytes(f.paymentId()),
                Binary.bytes(f.refundId()),
                f.businessDate(),
                f.bankAmount(),
                f.ourAmount(),
                run,
                run,
                Timestamp.from(now));
    }

    /** Seen again: still open (or open again), with the amounts as they are now. */
    public void seen(long id, Finding f, long run, Instant now, boolean reopen) {
        jdbc.update(
                "UPDATE discrepancies SET last_seen_run = ?, bank_amount = ?, our_amount = ?,"
                        + " refund_id = COALESCE(?, refund_id)"
                        + (reopen
                                ? ", status = 'OPEN', resolved_run = NULL, resolved_at = NULL,"
                                        + " detected_at = ?"
                                : "")
                        + " WHERE id = ?",
                reopen
                        ? new Object[] {
                            run,
                            f.bankAmount(),
                            f.ourAmount(),
                            Binary.bytes(f.refundId()),
                            Timestamp.from(now),
                            id
                        }
                        : new Object[] {
                            run, f.bankAmount(), f.ourAmount(), Binary.bytes(f.refundId()), id
                        });
    }

    public void resolve(long id, long run, Instant now) {
        jdbc.update(
                "UPDATE discrepancies SET status = 'RESOLVED', resolved_run = ?, resolved_at = ?"
                        + " WHERE id = ?",
                run,
                Timestamp.from(now),
                id);
    }

    public Optional<Owner> owner(UUID payment) {
        return jdbc
                .query(
                        "SELECT merchant_id, livemode FROM payments WHERE payment_id = ?",
                        (rs, n) -> new Owner(Binary.uuid(rs.getBytes(1)), rs.getBoolean(2)),
                        Binary.bytes(payment))
                .stream()
                .findFirst();
    }

    public Map<DiscrepancyKind, Integer> openByKind() {
        Map<DiscrepancyKind, Integer> counts = new HashMap<>();
        jdbc.query(
                "SELECT kind, COUNT(*) FROM discrepancies WHERE status = 'OPEN' GROUP BY kind",
                rs -> {
                    counts.put(DiscrepancyKind.valueOf(rs.getString(1)), rs.getInt(2));
                });
        return counts;
    }

    static String key(DiscrepancyKind kind, String requestId) {
        return kind + "|" + requestId;
    }

    private static Long nullableLong(ResultSet rs, int column) throws SQLException {
        long v = rs.getLong(column);
        return rs.wasNull() ? null : v;
    }
}
