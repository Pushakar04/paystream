package com.paystream.ledger.it;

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
 * The ledger's books are append-only <b>because MySQL says so</b> (design §2.7, F8-e).
 *
 * <p>No Spring and no shortcuts: MySQL starts with the <b>real</b> {@code deploy/.../mysql/init}
 * scripts in {@code /docker-entrypoint-initdb.d}, exactly as Compose creates a fresh volume. Flyway
 * then migrates as {@code ledger_migrator}, and every check connects as {@code ledger_app}, the
 * user the running service has.
 */
class LedgerGrantsIT {

    static final Path INIT = Path.of("../../deploy/docker-compose/mysql/init").toAbsolutePath();
    static final String APP_PW = "app-pw-for-tests";
    static final String MIGRATOR_PW = "migrator-pw-for-tests";

    static final MySQLContainer MYSQL =
            new MySQLContainer(ContainerImages.MYSQL)
                    .withDatabaseName("ledger_db")
                    .withEnv("PAYSTREAM_DB_APP_PASSWORD", APP_PW)
                    .withEnv("PAYSTREAM_DB_MIGRATOR_PASSWORD", MIGRATOR_PW)
                    .withCopyFileToContainer(
                            MountableFile.forHostPath(INIT), "/docker-entrypoint-initdb.d/");

    @BeforeAll
    static void start() throws SQLException {
        MYSQL.start();
        Flyway.configure()
                .dataSource(url(), "ledger_migrator", MIGRATOR_PW)
                .locations("classpath:db/migration")
                .load()
                .migrate();
        appendOneRowEverywhere();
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
                + "/ledger_db?useSSL=false&allowPublicKeyRetrieval=true";
    }

    static Connection app() throws SQLException {
        return DriverManager.getConnection(url(), "ledger_app", APP_PW);
    }

    /** Runs one statement as ledger_app; returns the MySQL error code, 0 for success. */
    static int asApp(String sql) {
        try (Connection c = app();
                Statement s = c.createStatement()) {
            s.execute(sql);
            return 0;
        } catch (SQLException e) {
            return e.getErrorCode();
        }
    }

    static final int TABLE_ACCESS_DENIED = 1142; // ER_TABLEACCESS_DENIED_ERROR
    static final int DB_ACCESS_DENIED = 1044; // ER_DBACCESS_DENIED_ERROR

    static final String ACCOUNT = "UNHEX('01900000000070008000000000000001')";
    static final String ENTRY = "UNHEX('01900000000070008000000000000002')";

    /** As ledger_app: one row in each table. If any INSERT were denied, every test would fail. */
    static void appendOneRowEverywhere() throws SQLException {
        try (Connection c = app();
                Statement s = c.createStatement()) {
            s.execute(
                    "INSERT INTO accounts VALUES ("
                            + ACCOUNT
                            + ", 'fee_revenue:INR:test',"
                            + " 'FEE_REVENUE', 'PLATFORM', NULL, 'INR', FALSE, 'CREDIT', NOW(6))");
            s.execute(
                    "INSERT INTO journal_entries VALUES ("
                            + ENTRY
                            + ", 'PAYMENT_CAPTURE',"
                            + " 'PAYMENT', "
                            + ACCOUNT
                            + ", "
                            + ACCOUNT
                            + ", 'grants-test', "
                            + ACCOUNT
                            + ", NULL, 'INR', FALSE, 'grants test', NOW(6), NOW(6))");
            s.execute(
                    "INSERT INTO ledger_lines (journal_entry_id, account_id, direction, amount,"
                            + " currency, created_at) VALUES ("
                            + ENTRY
                            + ", "
                            + ACCOUNT
                            + ", 'CREDIT', 5, 'INR', NOW(6))");
            s.execute("INSERT INTO account_balances VALUES (" + ACCOUNT + ", 0, 0, NOW(6))");
        }
    }

    @Test
    void theAppCanAppendToTheBooks() {
        for (String table :
                List.of("accounts", "journal_entries", "ledger_lines", "account_balances")) {
            assertThat(asApp("SELECT 1 FROM " + table + " LIMIT 1")).as(table).isZero();
        }
    }

    @Test
    void historyCanNotBeEditedOrDeleted() {
        assertThat(asApp("UPDATE journal_entries SET description = 'edited'"))
                .isEqualTo(TABLE_ACCESS_DENIED);
        assertThat(asApp("DELETE FROM journal_entries")).isEqualTo(TABLE_ACCESS_DENIED);
        assertThat(asApp("UPDATE ledger_lines SET amount = amount * 2"))
                .isEqualTo(TABLE_ACCESS_DENIED);
        assertThat(asApp("DELETE FROM ledger_lines")).isEqualTo(TABLE_ACCESS_DENIED);
        assertThat(asApp("UPDATE accounts SET currency = 'USD'")).isEqualTo(TABLE_ACCESS_DENIED);
        assertThat(asApp("DELETE FROM accounts")).isEqualTo(TABLE_ACCESS_DENIED);
    }

    @Test
    void runningBalancesAreTheOneThingThatChanges() {
        assertThat(
                        asApp(
                                "UPDATE account_balances SET balance = balance + 5, version ="
                                        + " version + 1"))
                .isZero();
    }

    @Test
    void theAppHasNoDdlAndNoOtherSchema() {
        assertThat(asApp("CREATE TABLE sneaky (id INT)")).isEqualTo(TABLE_ACCESS_DENIED);
        assertThat(asApp("DROP TABLE account_balances")).isEqualTo(TABLE_ACCESS_DENIED);
        assertThat(asApp("ALTER TABLE ledger_lines DROP CHECK ck_lines_amount"))
                .isEqualTo(TABLE_ACCESS_DENIED);
        assertThat(asApp("USE payment_db")).isEqualTo(DB_ACCESS_DENIED);
        assertThat(asApp("SELECT * FROM payment_db.payments")).isEqualTo(TABLE_ACCESS_DENIED);
    }

    @Test
    void reapplyingTheGrantsChangesNothing() throws Exception {
        List<String> before = grants();

        ExecResult rerun =
                MYSQL.execInContainer(
                        "sh",
                        "-c",
                        "mysql -uroot -p\"$MYSQL_ROOT_PASSWORD\""
                                + " < /docker-entrypoint-initdb.d/02-ledger-grants.sql");

        assertThat(rerun.getExitCode()).as(rerun.getStderr()).isZero();
        assertThat(grants()).isEqualTo(before);
        assertThat(before)
                .anyMatch(g -> g.contains("GRANT SELECT, INSERT ON `ledger_db`.*"))
                .noneMatch(g -> g.contains("`ledger_db`.* ") && g.contains("UPDATE"));
    }

    static List<String> grants() throws SQLException {
        List<String> grants = new ArrayList<>();
        try (Connection c = app();
                var rs = c.createStatement().executeQuery("SHOW GRANTS")) {
            while (rs.next()) {
                grants.add(rs.getString(1));
            }
        }
        return grants;
    }
}
