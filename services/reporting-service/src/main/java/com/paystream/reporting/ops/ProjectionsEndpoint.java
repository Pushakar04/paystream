package com.paystream.reporting.ops;

import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.boot.actuate.endpoint.InvalidEndpointRequestException;
import org.springframework.boot.actuate.endpoint.annotation.Endpoint;
import org.springframework.boot.actuate.endpoint.annotation.ReadOperation;
import org.springframework.boot.actuate.endpoint.annotation.WriteOperation;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * The operator's tool (phase-12 §2.10): {@code GET /actuator/projections} (archive and table
 * sizes), {@code POST /actuator/projections {"action":"verify"|"rebuild"}}. Management port only
 * (8187), never routed by the gateway; operator authentication is Phase 13, like reconciliation's
 * endpoint.
 */
@Component
@Endpoint(id = "projections")
public class ProjectionsEndpoint {

    private final ProjectionMaintenance maintenance;
    private final JdbcTemplate jdbc;

    public ProjectionsEndpoint(ProjectionMaintenance maintenance, JdbcTemplate jdbc) {
        this.maintenance = maintenance;
        this.jdbc = jdbc;
    }

    @ReadOperation
    public Map<String, Object> view() {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put(
                "event_log",
                jdbc.queryForMap(
                        "SELECT COUNT(*) AS events, COALESCE(MAX(seq), 0) AS last_seq,"
                                + " MIN(received_at) AS first_received FROM event_log"));
        for (String table : ProjectionMaintenance.TABLES) {
            view.put(table, jdbc.queryForObject("SELECT COUNT(*) FROM " + table, Long.class));
        }
        return view;
    }

    @WriteOperation
    public ProjectionMaintenance.Result run(String action) {
        return switch (action) {
            case "verify" -> maintenance.verify();
            case "rebuild" -> maintenance.rebuild();
            default ->
                    throw new InvalidEndpointRequestException(
                            "action must be verify or rebuild", "action must be verify or rebuild");
        };
    }
}
