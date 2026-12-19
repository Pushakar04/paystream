package com.paystream.merchant.it;

import static org.assertj.core.api.Assertions.assertThat;

import com.paystream.test.containers.ContainerImages;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.Container.ExecResult;
import org.testcontainers.mysql.MySQLContainer;
import org.testcontainers.utility.MountableFile;

/**
 * merchant_app may add to {@code audit_events} and read it, never change or delete it (Phase 13
 * §2.10, F13-i). Checked against the <b>real</b> init scripts as Compose runs them on a fresh
 * volume; Flyway migrates as merchant_migrator; every check connects as merchant_app.
 */
class MerchantGrantsIT {

    static final Path INIT = Path.of("../../deploy/docker-compose/mysql/init").toAbsolutePath();
    static final String APP_PW = "app-pw-for-tests";
    static final String MIGRATOR_PW = "migrator-pw-for-tests";
    static final int TABLE_ACCESS_DENIED = 1142;
    static final int DB_ACCESS_DENIED = 1044;

    /** Tables that are append-only on purpose: no UPDATE or DELETE grant, ever. */
    static final Set<String> APPEND_ONLY = Set.of("audit_events");

    /** Flyway's own table: written by the migrator, never by the app. */
    static final Set<String> NOT_THE_APPS = Set.of("flyway_schema_history");

    static final MySQLContainer MYSQL =
            new MySQLContainer(ContainerImages.MYSQL)
                    .withDatabaseName("merchant_db")
                    .withEnv("PAYSTREAM_DB_APP_PASSWORD", APP_PW)
                    .withEnv("PAYSTREAM_DB_MIGRATOR_PASSWORD", MIGRATOR_PW)
                    .withCopyFileToContainer(
                            MountableFile.forHostPath(INIT), "/docker-entrypoint-initdb.d/");

    static final String AUDIT_ROW =
            "INSERT INTO audit_events (id, merchant_id, actor_type, action, created_at) VALUES"
                    + " (UNHEX('01900000000070008000000000000001'),"
                    + " UNHEX('01900000000070008000000000000002'), 'SYSTEM', 'test.action',"
                    + " NOW(6))";

    @BeforeAll
    static void start() {
        MYSQL.start();
        Flyway.configure()
                .dataSource(url(), "merchant_migrator", MIGRATOR_PW)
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
                + "/merchant_db?useSSL=false&allowPublicKeyRetrieval=true"
                + "&connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true";
    }

    static int asApp(String sql) {
        try (Connection c = DriverManager.getConnection(url(), "merchant_app", APP_PW);
                Statement s = c.createStatement()) {
            s.execute(sql);
            return 0;
        } catch (SQLException e) {
            return e.getErrorCode();
        }
    }

    @Test
    void theAuditLogIsAppendOnly() {
        assertThat(asApp(AUDIT_ROW)).isZero();
        assertThat(asApp("SELECT * FROM audit_events")).isZero();
        assertThat(asApp("UPDATE audit_events SET action = 'forged'"))
                .isEqualTo(TABLE_ACCESS_DENIED);
        assertThat(asApp("DELETE FROM audit_events")).isEqualTo(TABLE_ACCESS_DENIED);
        assertThat(asApp("SELECT id FROM audit_events FOR UPDATE"))
                .as("locking a row needs UPDATE: the app can't")
                .isEqualTo(TABLE_ACCESS_DENIED);
    }

    @Test
    void theTablesThatChangeStillChange() {
        for (String table :
                List.of(
                        "merchants",
                        "merchant_users",
                        "api_keys",
                        "refresh_tokens",
                        "outbox_events",
                        "outbox_relay_lease")) {
            String column = table.equals("outbox_relay_lease") ? "name" : "id";
            assertThat(
                            asApp(
                                    "UPDATE "
                                            + table
                                            + " SET "
                                            + column
                                            + " = "
                                            + column
                                            + " WHERE 1 = 0"))
                    .as("UPDATE %s", table)
                    .isZero();
            assertThat(asApp("DELETE FROM " + table + " WHERE 1 = 0"))
                    .as("DELETE %s", table)
                    .isZero();
            assertThat(asApp("SELECT * FROM " + table + " WHERE 1 = 0 FOR UPDATE"))
                    .as("lock %s", table)
                    .isZero();
        }
    }

    /**
     * Every table the migrations create has a decision: either a table-level UPDATE/DELETE grant in
     * 05-merchant-grants.sql, or it is listed here as append-only. A new table with neither fails
     * here, before it fails in Compose with "UPDATE command denied".
     */
    @Test
    void everyTableIsEitherGrantedOrDeliberatelyAppendOnly() throws Exception {
        Set<String> tables = new TreeSet<>();
        try (Connection c = DriverManager.getConnection(url(), "merchant_app", APP_PW);
                Statement s = c.createStatement();
                ResultSet rs =
                        s.executeQuery(
                                "SELECT table_name FROM information_schema.tables"
                                        + " WHERE table_schema = 'merchant_db'")) {
            while (rs.next()) {
                tables.add(rs.getString(1));
            }
        }
        tables.removeAll(NOT_THE_APPS);
        Set<String> mutable = new TreeSet<>();
        Matcher m =
                Pattern.compile("ON `merchant_db`\\.`([a-z_]+)` TO")
                        .matcher(String.join("\n", grants()));
        while (m.find()) {
            mutable.add(m.group(1));
        }
        assertThat(tables).isNotEmpty().contains("audit_events");
        Set<String> decided = new TreeSet<>(mutable);
        decided.addAll(APPEND_ONLY);
        assertThat(decided).as("tables without a grant decision").containsAll(tables);
        assertThat(mutable).doesNotContainAnyElementsOf(APPEND_ONLY);
    }

    @Test
    void theAppHasNoDdlAndNoOtherSchema() {
        assertThat(asApp("CREATE TABLE sneaky (id INT)")).isEqualTo(TABLE_ACCESS_DENIED);
        assertThat(asApp("DROP TABLE audit_events")).isEqualTo(TABLE_ACCESS_DENIED);
        assertThat(asApp("ALTER TABLE audit_events ADD COLUMN x INT"))
                .isEqualTo(TABLE_ACCESS_DENIED);
        assertThat(asApp("USE payment_db")).isEqualTo(DB_ACCESS_DENIED);
    }

    @Test
    void reapplyingTheGrantsChangesNothing() throws Exception {
        List<String> before = grants();
        ExecResult rerun =
                MYSQL.execInContainer(
                        "sh",
                        "-c",
                        "mysql -uroot -p\"$MYSQL_ROOT_PASSWORD\""
                                + " < /docker-entrypoint-initdb.d/05-merchant-grants.sql");
        assertThat(rerun.getExitCode()).as(rerun.getStderr()).isZero();
        assertThat(grants()).isEqualTo(before);
        assertThat(before)
                .contains("GRANT SELECT, INSERT ON `merchant_db`.* TO `merchant_app`@`%`")
                .noneMatch(g -> g.contains("`audit_events`"));
    }

    static List<String> grants() throws Exception {
        ExecResult r =
                MYSQL.execInContainer(
                        "sh",
                        "-c",
                        "mysql -uroot -p\"$MYSQL_ROOT_PASSWORD\" -N -e"
                                + " \"SHOW GRANTS FOR 'merchant_app'@'%'\"");
        List<String> out = new ArrayList<>(List.of(r.getStdout().strip().split("\n")));
        out.sort(String::compareTo);
        return out;
    }
}
