package com.paystream.notification.it;

import static org.assertj.core.api.Assertions.assertThat;

import com.paystream.test.containers.ContainerImages;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.Container.ExecResult;
import org.testcontainers.mysql.MySQLContainer;
import org.testcontainers.utility.MountableFile;

/**
 * notification_app has no DELETE on its own tables (design §4): deleting an endpoint is a status
 * change and the delivery log is kept. The one exception is the inbox ({@code processed_events}),
 * whose purge needs DELETE on that table only. Since Phase 13c UPDATE is table by table too, so
 * that {@code audit_events} (and the event bodies and attempt records) are append-only (F13-j).
 * Checked against the <b>real</b> init scripts, as Compose runs them on a fresh volume; Flyway
 * migrates as notification_migrator; every check connects as notification_app.
 */
class NotificationGrantsIT {

    static final Path INIT = Path.of("../../deploy/docker-compose/mysql/init").toAbsolutePath();
    static final String APP_PW = "app-pw-for-tests";
    static final String MIGRATOR_PW = "migrator-pw-for-tests";
    static final int TABLE_ACCESS_DENIED = 1142;
    static final int DB_ACCESS_DENIED = 1044;

    static final MySQLContainer MYSQL =
            new MySQLContainer(ContainerImages.MYSQL)
                    .withDatabaseName("notification_db")
                    .withEnv("PAYSTREAM_DB_APP_PASSWORD", APP_PW)
                    .withEnv("PAYSTREAM_DB_MIGRATOR_PASSWORD", MIGRATOR_PW)
                    .withCopyFileToContainer(
                            MountableFile.forHostPath(INIT), "/docker-entrypoint-initdb.d/");

    static final String ROW =
            "INSERT INTO webhook_endpoints (id, merchant_id, livemode, url, enabled_events,"
                    + " status, secret_ciphertext, secret_key_id, created_at, updated_at) VALUES"
                    + " (UNHEX('01900000000070008000000000000001'),"
                    + " UNHEX('01900000000070008000000000000002'), FALSE, 'https://h.example/',"
                    + " JSON_ARRAY('*'), 'ENABLED', x'00', 'k1', NOW(6), NOW(6))";

    @BeforeAll
    static void start() {
        MYSQL.start();
        Flyway.configure()
                .dataSource(url(), "notification_migrator", MIGRATOR_PW)
                .locations("classpath:db/migration")
                .load()
                .migrate();
    }

    @AfterAll
    static void stop() {
        MYSQL.stop();
    }

    static String url() {
        return "jdbc:mysql://"
                + MYSQL.getHost()
                + ":"
                + MYSQL.getMappedPort(3306)
                + "/notification_db?useSSL=false&allowPublicKeyRetrieval=true"
                + "&connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true";
    }

    static int asApp(String sql) {
        try (Connection c = DriverManager.getConnection(url(), "notification_app", APP_PW);
                Statement s = c.createStatement()) {
            s.execute(sql);
            return 0;
        } catch (SQLException e) {
            return e.getErrorCode();
        }
    }

    @Test
    void theAppReadsInsertsAndUpdatesButNeverDeletes() {
        assertThat(asApp(ROW)).isZero();
        assertThat(asApp("SELECT 1 FROM webhook_endpoints")).isZero();
        assertThat(asApp("UPDATE webhook_endpoints SET status = 'DELETED'")).isZero();
        assertThat(asApp("DELETE FROM webhook_endpoints")).isEqualTo(TABLE_ACCESS_DENIED);
    }

    @Test
    void theOnlyDeleteIsTheInboxPurge() {
        assertThat(asApp("DELETE FROM processed_events WHERE processed_at < '2000-01-01'"))
                .isZero();
        assertThat(asApp("DELETE FROM webhook_deliveries")).isEqualTo(TABLE_ACCESS_DENIED);
        assertThat(asApp("DELETE FROM webhook_delivery_attempts")).isEqualTo(TABLE_ACCESS_DENIED);
        assertThat(asApp("DELETE FROM webhook_events")).isEqualTo(TABLE_ACCESS_DENIED);
    }

    @Test
    void theDeliveryTablesRejectInconsistentRows() {
        String event =
                "INSERT INTO webhook_events (id, merchant_id, livemode, type, object_id, body,"
                    + " created_at, received_at) VALUES (UNHEX('01900000000070008000000000000010'),"
                    + " UNHEX('01900000000070008000000000000002'), FALSE, 'payment.captured',"
                    + " 'pay_x', x'7b7d', NOW(6), NOW(6))";
        assertThat(asApp(ROW.replace("0001'", "0011'"))).isZero();
        assertThat(asApp(event)).isZero();
        String delivery =
                "INSERT INTO webhook_deliveries (id, event_id, endpoint_id, status, attempts,"
                        + " next_attempt_at, lease_until, dead_reason, created_at, completed_at)"
                        + " VALUES (UNHEX('0190000000007000800000000000002%s'),"
                        + " UNHEX('01900000000070008000000000000010'),"
                        + " UNHEX('01900000000070008000000000000011'), %s, NOW(6), %s)";
        // PENDING needs next_attempt_at and nothing else
        assertThat(asApp(delivery.formatted("1", "'PENDING', 0, NULL, NULL, NULL", "NULL")))
                .isNotZero();
        // IN_FLIGHT needs a lease
        assertThat(asApp(delivery.formatted("2", "'IN_FLIGHT', 1, NULL, NULL, NULL", "NULL")))
                .isNotZero();
        // DEAD needs a reason and a completion time
        assertThat(asApp(delivery.formatted("3", "'DEAD', 11, NULL, NULL, NULL", "NOW(6)")))
                .isNotZero();
        assertThat(asApp(delivery.formatted("4", "'PENDING', -1, NOW(6), NULL, NULL", "NULL")))
                .isNotZero();
        assertThat(asApp(delivery.formatted("5", "'PENDING', 0, NOW(6), NULL, NULL", "NULL")))
                .isZero();
    }

    @Test
    void theAuditLogAndTheRecordsOfWhatWasSentAreAppendOnly() {
        assertThat(
                        asApp(
                                "INSERT INTO audit_events (id, merchant_id, livemode, actor_type,"
                                    + " actor_id, action, target_type, target_id, created_at)"
                                    + " VALUES (UNHEX('01900000000070008000000000000030'),"
                                    + " UNHEX('01900000000070008000000000000002'), FALSE, 'USER',"
                                    + " UNHEX('01900000000070008000000000000031'),"
                                    + " 'webhook_endpoint.created', 'webhook_endpoint',"
                                    + " UNHEX('01900000000070008000000000000001'), NOW(6))"))
                .isZero();
        assertThat(asApp("SELECT * FROM audit_events")).isZero();
        for (String table :
                List.of("audit_events", "webhook_events", "webhook_delivery_attempts")) {
            assertThat(asApp("UPDATE " + table + " SET id = id"))
                    .as(table)
                    .isEqualTo(TABLE_ACCESS_DENIED);
            assertThat(asApp("DELETE FROM " + table)).as(table).isEqualTo(TABLE_ACCESS_DENIED);
        }
        assertThat(asApp("SELECT id FROM audit_events FOR UPDATE")).isEqualTo(TABLE_ACCESS_DENIED);
        // an actor is a user or an API key, never anonymous
        assertThat(
                        asApp(
                                "INSERT INTO audit_events (id, merchant_id, livemode, actor_type,"
                                    + " actor_id, action, target_type, target_id, created_at)"
                                    + " VALUES (UNHEX('01900000000070008000000000000032'),"
                                    + " UNHEX('01900000000070008000000000000002'), FALSE, 'SYSTEM',"
                                    + " UNHEX('01900000000070008000000000000031'), 'x', 'y',"
                                    + " UNHEX('01900000000070008000000000000001'), NOW(6))"))
                .isNotZero();
    }

    @Test
    void theClaimStillLocksDeliveries() {
        assertThat(
                        asApp(
                                "SELECT id FROM webhook_deliveries WHERE status = 'PENDING'"
                                        + " FOR UPDATE SKIP LOCKED"))
                .isZero();
        assertThat(asApp("UPDATE webhook_deliveries SET attempts = attempts WHERE 1 = 0")).isZero();
    }

    /** A table with no decision here fails before Compose says "UPDATE command denied". */
    @Test
    void everyTableIsKnown() throws Exception {
        java.util.Set<String> tables = new java.util.TreeSet<>();
        try (Connection c = DriverManager.getConnection(url(), "notification_app", APP_PW);
                Statement s = c.createStatement();
                java.sql.ResultSet rs =
                        s.executeQuery(
                                "SELECT table_name FROM information_schema.tables"
                                        + " WHERE table_schema = 'notification_db'"
                                        + " AND table_name <> 'flyway_schema_history'")) {
            while (rs.next()) {
                tables.add(rs.getString(1));
            }
        }
        assertThat(tables)
                .containsExactlyInAnyOrder(
                        "audit_events",
                        "processed_events",
                        "webhook_deliveries",
                        "webhook_delivery_attempts",
                        "webhook_endpoints",
                        "webhook_events");
    }

    @Test
    void theAppHasNoDdlAndNoOtherSchema() {
        assertThat(asApp("CREATE TABLE sneaky (id INT)")).isEqualTo(TABLE_ACCESS_DENIED);
        assertThat(asApp("DROP TABLE webhook_endpoints")).isEqualTo(TABLE_ACCESS_DENIED);
        assertThat(asApp("USE payment_db")).isEqualTo(DB_ACCESS_DENIED);
    }

    @Test
    void theSchemaRejectsInconsistentRows() {
        // DISABLED needs a reason; rotation columns go together; at least one event type
        assertThat(asApp(ROW.replace("'ENABLED'", "'DISABLED'"))).isNotZero();
        assertThat(asApp(ROW.replace("JSON_ARRAY('*')", "JSON_ARRAY()"))).isNotZero();
    }

    @Test
    void reapplyingTheGrantsChangesNothing() throws Exception {
        List<String> before = grants();
        ExecResult rerun =
                MYSQL.execInContainer(
                        "sh",
                        "-c",
                        "mysql -uroot -p\"$MYSQL_ROOT_PASSWORD\""
                                + " < /docker-entrypoint-initdb.d/03-notification-grants.sql");
        assertThat(rerun.getExitCode()).as(rerun.getStderr()).isZero();
        assertThat(grants()).isEqualTo(before);
        assertThat(before)
                .contains("GRANT SELECT, INSERT ON `notification_db`.* TO `notification_app`@`%`")
                .noneMatch(g -> g.contains("`audit_events`"))
                .filteredOn(g -> g.contains("DELETE"))
                .singleElement()
                .satisfies(g ->
                        assertThat(g)
                                .endsWith(
                                        "ON `notification_db`.`processed_events` TO"
                                                + " `notification_app`@`%`"));
    }

    static List<String> grants() throws Exception {
        ExecResult r =
                MYSQL.execInContainer(
                        "sh",
                        "-c",
                        "mysql -uroot -p\"$MYSQL_ROOT_PASSWORD\" -N -e"
                                + " \"SHOW GRANTS FOR 'notification_app'@'%'\"");
        List<String> out = new ArrayList<>(List.of(r.getStdout().strip().split("\n")));
        out.sort(String::compareTo);
        return out;
    }
}
