package com.paystream.recon.ops;

import com.paystream.common.id.IdPrefix;
import com.paystream.common.id.PublicIds;
import com.paystream.recon.infrastructure.Binary;
import com.paystream.recon.run.Reconciliation;
import com.paystream.recon.run.RunSummary;
import java.sql.Timestamp;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.boot.actuate.endpoint.annotation.Endpoint;
import org.springframework.boot.actuate.endpoint.annotation.ReadOperation;
import org.springframework.boot.actuate.endpoint.annotation.WriteOperation;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * The operator's view (P9-12): {@code GET /actuator/reconciliation} (files, recent runs, open
 * discrepancies) and {@code POST /actuator/reconciliation} (rescan: ingest what's new, run now).
 * Served on the management port only (8186), never routed by the gateway; Phase 13 adds operator
 * authentication and may move it to {@code /admin/v1}.
 */
@Component
@Endpoint(id = "reconciliation")
public class ReconciliationEndpoint {

    private static final int LIMIT = 100;

    private final JdbcTemplate jdbc;
    private final Reconciliation reconciliation;

    public ReconciliationEndpoint(JdbcTemplate jdbc, Reconciliation reconciliation) {
        this.jdbc = jdbc;
        this.reconciliation = reconciliation;
    }

    @ReadOperation
    public Map<String, Object> view() {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put(
                "files",
                jdbc.queryForMap(
                        "SELECT COUNT(*) AS ingested, MIN(business_date) AS first_date,"
                                + " MAX(business_date) AS last_date FROM recon_files"));
        view.put(
                "runs",
                jdbc.queryForList(
                        "SELECT id, trigger_kind, up_to_date, matched, awaiting, resolved, opened,"
                                + " closed, open_after, started_at, finished_at"
                                + " FROM recon_runs ORDER BY id DESC LIMIT 10"));
        view.put(
                "resolutions_pending_announcement",
                jdbc.queryForObject(
                        "SELECT COUNT(*) FROM resolutions WHERE emitted_at IS NULL", Long.class));
        view.put("open_discrepancies", open());
        return view;
    }

    /** Ingest what's new and run now, e.g. after fixing a projection or replaying a DLT. */
    @WriteOperation
    public RunSummary rescan() {
        return reconciliation.rescan();
    }

    private List<Map<String, Object>> open() {
        return jdbc.query(
                "SELECT kind, request_id, payment_id, refund_id, business_date, bank_amount,"
                        + " our_amount, first_seen_run, last_seen_run, detected_at"
                        + " FROM discrepancies WHERE status = 'OPEN' ORDER BY id LIMIT "
                        + LIMIT,
                (rs, n) -> {
                    Map<String, Object> row = new LinkedHashMap<>();
                    row.put("kind", rs.getString("kind"));
                    row.put("request_id", rs.getString("request_id"));
                    row.put(
                            "payment_id",
                            PublicIds.encode(
                                    IdPrefix.PAYMENT, Binary.uuid(rs.getBytes("payment_id"))));
                    byte[] refund = rs.getBytes("refund_id");
                    row.put(
                            "refund_id",
                            refund == null
                                    ? null
                                    : PublicIds.encode(IdPrefix.REFUND, Binary.uuid(refund)));
                    row.put("business_date", rs.getObject("business_date").toString());
                    row.put("bank_amount", rs.getObject("bank_amount"));
                    row.put("our_amount", rs.getObject("our_amount"));
                    row.put("first_seen_run", rs.getLong("first_seen_run"));
                    row.put("last_seen_run", rs.getLong("last_seen_run"));
                    Timestamp detected = rs.getTimestamp("detected_at");
                    row.put("detected_at", detected.toInstant().toString());
                    return row;
                });
    }
}
