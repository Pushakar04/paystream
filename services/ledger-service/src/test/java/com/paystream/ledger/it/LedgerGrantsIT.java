package com.paystream.ledger.it;

import static org.assertj.core.api.Assertions.assertThat;

import com.paystream.common.id.IdPrefix;
import com.paystream.common.id.PublicIds;
import com.paystream.common.id.UuidV7;
import com.paystream.ledger.application.PostingResult;
import com.paystream.ledger.application.PostingService;
import com.paystream.ledger.domain.AccountKey;
import com.paystream.ledger.domain.AccountType;
import com.paystream.ledger.domain.CaptureFact;
import com.paystream.ledger.domain.FeeSchedule;
import com.paystream.ledger.domain.JournalEntry;
import com.paystream.ledger.domain.PostingRules;
import com.paystream.ledger.infrastructure.AccountStore;
import com.paystream.ledger.infrastructure.JournalStore;
import com.paystream.test.containers.ContainerImages;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;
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
                + "/ledger_db?useSSL=false&allowPublicKeyRetrieval=true"
                + "&connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true";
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

    // --- The service's own statements, as ledger_app (found by the Phase 8 E2E, §14.2) ---------
    // The tests above check SQL written by hand. These run PostingService itself: before 8c it
    // opened accounts with INSERT ... ON DUPLICATE KEY UPDATE, which MySQL refuses without the
    // UPDATE privilege, so every real capture was dead-lettered while all ITs (connected as an
    // all-powerful test user) passed.

    static DataSource appDataSource() {
        return new DriverManagerDataSource(url(), "ledger_app", APP_PW);
    }

    static PostingService postingAsApp(DataSource ds) {
        JdbcTemplate jdbc = new JdbcTemplate(ds);
        return new PostingService(
                new AccountStore(jdbc),
                new JournalStore(jdbc),
                Clock.systemUTC(),
                new SimpleMeterRegistry());
    }

    static JournalEntry capture(String merchant, String payment, long amount) {
        Instant at = Instant.now().truncatedTo(ChronoUnit.MILLIS);
        return PostingRules.capture(
                UuidV7.next(),
                new CaptureFact(
                        payment,
                        merchant,
                        amount,
                        "INR",
                        false,
                        at,
                        PublicIds.newId(IdPrefix.EVENT)),
                new FeeSchedule(200));
    }

    @Test
    void theServicePostsAsLedgerApp() {
        DataSource ds = appDataSource();
        PostingService posting = postingAsApp(ds);
        TransactionTemplate tx = new TransactionTemplate(new DataSourceTransactionManager(ds));
        String merchant = PublicIds.newId(IdPrefix.MERCHANT);
        JournalEntry first = capture(merchant, PublicIds.newId(IdPrefix.PAYMENT), 125_000);

        JournalEntry second = capture(merchant, PublicIds.newId(IdPrefix.PAYMENT), 10_000);
        PostingResult opened = tx.execute(t -> posting.post(first)); // opens 3 accounts
        PostingResult replayed = tx.execute(t -> posting.post(first));
        PostingResult reused =
                tx.execute(t -> posting.post(second)); // accounts exist, balance moves

        assertThat(opened).isEqualTo(PostingResult.POSTED);
        assertThat(replayed).isEqualTo(PostingResult.DUPLICATE);
        assertThat(reused).isEqualTo(PostingResult.POSTED);
    }

    /**
     * The account-opening race, made deterministic. B reads first (its REPEATABLE READ snapshot now
     * predates A's account), A opens the account, B tries to open it too and waits on the unique
     * key, A commits, B gets the duplicate key. B must then see A's account: a plain SELECT would
     * read B's old snapshot and find nothing; the locking read sees the committed row.
     */
    @Test
    void twoTransactionsOpeningTheSameAccountAgreeOnOne() throws Exception {
        DataSource ds = appDataSource();
        AccountStore accounts = new AccountStore(new JdbcTemplate(ds));
        DataSourceTransactionManager manager = new DataSourceTransactionManager(ds);
        AccountKey key =
                AccountKey.merchant(
                        AccountType.MERCHANT_PAYABLE,
                        PublicIds.newId(IdPrefix.MERCHANT),
                        "INR",
                        false);
        Instant now = Instant.now();
        CountDownLatch bHasSnapshot = new CountDownLatch(1);
        CountDownLatch aOpened = new CountDownLatch(1);

        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<UUID> b =
                    pool.submit(() ->
                            new TransactionTemplate(manager)
                                    .execute(t -> {
                                        new JdbcTemplate(ds)
                                                .queryForObject(
                                                        "SELECT COUNT(*) FROM accounts",
                                                        Long.class); // snapshot
                                        bHasSnapshot.countDown();
                                        await(aOpened);
                                        return accounts.idFor(key, now); // blocks on A
                                    }));
            await(bHasSnapshot);
            UUID a =
                    new TransactionTemplate(manager)
                            .execute(t -> {
                                UUID id = accounts.idFor(key, now);
                                aOpened.countDown();
                                sleep(500); // B is now waiting on the unique key
                                return id;
                            }); // commit: B's INSERT fails with a duplicate key

            assertThat(b.get(30, TimeUnit.SECONDS)).isEqualTo(a);
        } finally {
            pool.shutdownNow();
        }
        try (Connection c = app();
                var rs =
                        c.createStatement()
                                .executeQuery(
                                        "SELECT (SELECT COUNT(*) FROM accounts WHERE code = '"
                                                + key.code()
                                                + "'), (SELECT COUNT(*) FROM account_balances b"
                                                + " JOIN accounts a ON a.id = b.account_id WHERE"
                                                + " a.code = '"
                                                + key.code()
                                                + "')")) {
            rs.next();
            assertThat(rs.getInt(1)).as("accounts").isEqualTo(1);
            assertThat(rs.getInt(2)).as("balance rows").isEqualTo(1);
        }
    }

    /** The same race for a whole entry: B must recognise A's entry as a replay, not lose it. */
    @Test
    void aReplayRacingTheOriginalIsRecognisedAsADuplicate() throws Exception {
        DataSource ds = appDataSource();
        PostingService posting = postingAsApp(ds);
        DataSourceTransactionManager manager = new DataSourceTransactionManager(ds);
        JournalEntry entry =
                capture(
                        PublicIds.newId(IdPrefix.MERCHANT),
                        PublicIds.newId(IdPrefix.PAYMENT),
                        7_000);
        JournalEntry replay = // same business fact, another event and entry id (8b's second lock)
                capture(entry.merchantId(), entry.referenceId(), 7_000);
        CountDownLatch bHasSnapshot = new CountDownLatch(1);
        CountDownLatch aPosted = new CountDownLatch(1);

        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<PostingResult> b =
                    pool.submit(() ->
                            new TransactionTemplate(manager)
                                    .execute(t -> {
                                        new JdbcTemplate(ds)
                                                .queryForObject(
                                                        "SELECT COUNT(*) FROM journal_entries",
                                                        Long.class); // snapshot
                                        bHasSnapshot.countDown();
                                        await(aPosted);
                                        return posting.post(replay); // blocks on A
                                    }));
            await(bHasSnapshot);
            PostingResult a =
                    new TransactionTemplate(manager)
                            .execute(t -> {
                                PostingResult r = posting.post(entry);
                                aPosted.countDown();
                                sleep(500);
                                return r;
                            });

            assertThat(a).isEqualTo(PostingResult.POSTED);
            assertThat(b.get(30, TimeUnit.SECONDS)).isEqualTo(PostingResult.DUPLICATE);
        } finally {
            pool.shutdownNow();
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(30, TimeUnit.SECONDS)) {
                throw new AssertionError("timed out");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(e);
        }
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(e);
        }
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
