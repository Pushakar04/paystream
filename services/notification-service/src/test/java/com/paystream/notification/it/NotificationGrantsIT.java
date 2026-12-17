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
 * notification_app has no DELETE (design §4): deleting an endpoint is a status change and the
 * delivery log is kept. Checked against the <b>real</b> init scripts, as Compose runs them on a
 * fresh volume; Flyway migrates as notification_migrator; every check connects as notification_app.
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
                + "/notification_db?useSSL=false&allowPublicKeyRetrieval=true";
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
                .anyMatch(g -> g.contains("GRANT SELECT, INSERT, UPDATE ON `notification_db`.*"))
                .noneMatch(g -> g.contains("DELETE"));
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
