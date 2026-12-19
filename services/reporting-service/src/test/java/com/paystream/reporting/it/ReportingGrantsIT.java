package com.paystream.reporting.it;

import static org.assertj.core.api.Assertions.assertThat;

import com.paystream.test.containers.ContainerImages;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.testcontainers.mysql.MySQLContainer;
import org.testcontainers.utility.MountableFile;

/**
 * The event archive is append-only <b>because MySQL says so</b> (phase-12 §4, P12-2): the facts a
 * rebuild replays can't be edited by the service that reads them.
 *
 * <p>No Spring: MySQL starts with the <b>real</b> {@code deploy/.../mysql/init} scripts, exactly as
 * Compose creates a fresh volume. Flyway migrates as {@code reporting_migrator}, and every check
 * connects as {@code reporting_app}, the user the running service has.
 */
class ReportingGrantsIT {

    static final Path INIT = Path.of("../../deploy/docker-compose/mysql/init").toAbsolutePath();
    static final String APP_PW = "app-pw-for-tests"; // TEST-ONLY
    static final String MIGRATOR_PW = "migrator-pw-for-tests"; // TEST-ONLY

    static final MySQLContainer MYSQL =
            new MySQLContainer(ContainerImages.MYSQL)
                    .withDatabaseName("reporting_db")
                    .withEnv("PAYSTREAM_DB_APP_PASSWORD", APP_PW)
                    .withEnv("PAYSTREAM_DB_MIGRATOR_PASSWORD", MIGRATOR_PW)
                    .withCopyFileToContainer(
                            MountableFile.forHostPath(INIT), "/docker-entrypoint-initdb.d/");

    static final int TABLE_ACCESS_DENIED = 1142; // ER_TABLEACCESS_DENIED_ERROR
    static final int DB_ACCESS_DENIED = 1044; // ER_DBACCESS_DENIED_ERROR

    static final String ID = "UNHEX('01900000000070008000000000000001')";

    @BeforeAll
    static void start() throws SQLException {
        MYSQL.start();
        Flyway.configure()
                .dataSource(url(), "reporting_migrator", MIGRATOR_PW)
                .locations("classpath:db/migration")
                .load()
                .migrate();
        try (Connection c = app();
                Statement s = c.createStatement()) {
            s.execute(
                    "INSERT INTO event_log (event_id, topic, kafka_partition, kafka_offset,"
                            + " event_type, event_version, aggregate_id, merchant_id,"
                            + " occurred_at, received_at, payload) VALUES ("
                            + ID
                            + ", 't', 0, 0, 'payment.created', 1, "
                            + ID
                            + ", "
                            + ID
                            + ", NOW(6), NOW(6), 'x')");
            s.execute(
                    "INSERT INTO payment_read_model (payment_id, merchant_id, livemode,"
                            + " last_event_at) VALUES ("
                            + ID
                            + ", "
                            + ID
                            + ", FALSE, NOW(6))");
            s.execute(
                    "INSERT INTO merchant_stats_15m (merchant_id, livemode, currency,"
                            + " bucket_start) VALUES ("
                            + ID
                            + ", FALSE, 'INR', '2026-12-01 18:15:00')");
        }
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
                + "/reporting_db?useSSL=false&allowPublicKeyRetrieval=true"
                + "&connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true";
    }

    static Connection app() throws SQLException {
        return DriverManager.getConnection(url(), "reporting_app", APP_PW);
    }

    /** Runs one statement as reporting_app; returns the MySQL error code, 0 for success. */
    static int asApp(String sql) {
        try (Connection c = app();
                Statement s = c.createStatement()) {
            s.execute(sql);
            return 0;
        } catch (SQLException e) {
            return e.getErrorCode();
        }
    }

    @Test
    void theArchiveCanBeAppendedToAndRead() {
        assertThat(asApp("SELECT COUNT(*) FROM event_log")).isZero();
    }

    @Test
    void theArchiveCanNotBeEditedOrDeleted() {
        assertThat(asApp("UPDATE event_log SET event_type = 'edited'"))
                .isEqualTo(TABLE_ACCESS_DENIED);
        assertThat(asApp("DELETE FROM event_log")).isEqualTo(TABLE_ACCESS_DENIED);
        assertThat(asApp("TRUNCATE TABLE event_log")).isNotZero();
    }

    @Test
    void theReadModelsAreUpdatedInPlace() {
        assertThat(asApp("UPDATE payment_read_model SET fee_amount = fee_amount + 1")).isZero();
        assertThat(asApp("UPDATE merchant_stats_15m SET created_count = created_count + 1"))
                .isZero();
    }

    @Test
    void theAppCanNotChangeTheSchema() {
        assertThat(asApp("DROP TABLE event_log")).isNotZero();
        assertThat(asApp("ALTER TABLE event_log ADD COLUMN x INT")).isNotZero();
        assertThat(asApp("CREATE TABLE sneaky (id INT)")).isNotZero();
    }

    /** Phase 12c: the rebuild's swap works as reporting_app; the archive still can't be moved. */
    @Test
    void theAppCanSwapARebuiltProjectionButNotTheArchive() {
        assertThat(asApp("CREATE TABLE payment_read_model_rebuild LIKE payment_read_model"))
                .isZero();
        assertThat(asApp("CREATE TABLE merchant_stats_15m_rebuild LIKE merchant_stats_15m"))
                .isZero();
        assertThat(
                        asApp(
                                "RENAME TABLE payment_read_model TO payment_read_model_old,"
                                        + " payment_read_model_rebuild TO payment_read_model,"
                                        + " merchant_stats_15m TO merchant_stats_15m_old,"
                                        + " merchant_stats_15m_rebuild TO merchant_stats_15m"))
                .isZero();
        assertThat(asApp("DROP TABLE payment_read_model_old, merchant_stats_15m_old")).isZero();
        // the live names keep their grants after the swap
        assertThat(asApp("UPDATE payment_read_model SET fee_amount = fee_amount + 1")).isZero();

        assertThat(asApp("RENAME TABLE event_log TO event_log_old")).isNotZero();
        assertThat(asApp("CREATE TABLE event_log_rebuild LIKE event_log")).isNotZero();
    }

    @Test
    void theProjectionLockCanBeSharedAndTaken() {
        assertThat(asApp("SELECT id FROM projection_lock WHERE id = 1 FOR SHARE")).isZero();
        assertThat(asApp("SELECT id FROM projection_lock WHERE id = 1 FOR UPDATE")).isZero();
        assertThat(asApp("DELETE FROM projection_lock")).isEqualTo(TABLE_ACCESS_DENIED);
    }
}
