package com.paystream.reporting.it;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

import com.paystream.common.id.IdPrefix;
import com.paystream.common.id.PublicIds;
import com.paystream.events.EventEnvelope;
import com.paystream.events.payment.CaptureMethod;
import com.paystream.reporting.infrastructure.Binary;
import com.paystream.reporting.ops.ProjectionMaintenance;
import com.paystream.reporting.ops.ProjectionMaintenance.Result;
import com.paystream.reporting.ops.TableChecksum;
import com.paystream.reporting.ops.TableChecksum.Difference;
import com.paystream.reporting.projection.ProjectionConfig;
import com.paystream.reporting.projection.ProjectionLock;
import com.paystream.reporting.projection.Projector;
import com.paystream.reporting.support.AbstractReportingIT;
import com.paystream.reporting.support.TestPayment;
import com.paystream.reporting.support.Workload;
import io.micrometer.core.instrument.MeterRegistry;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** Verify and rebuild against the running consumer (phase-12 §2.10, §14; F12-i, F12-k, F12-l). */
class RebuildIT extends AbstractReportingIT {

    static final Instant T0 = Instant.parse("2026-12-01T00:00:00Z");

    @Autowired ProjectionMaintenance maintenance;
    @Autowired ProjectionLock lock;
    @Autowired MeterRegistry meters;
    @Autowired DataSource dataSource;
    @Autowired PlatformTransactionManager transactions;

    /** F12-i (exit criterion): after a mixed workload, the archive replays to the same tables. */
    @Test
    void verifyFindsNoDifferenceAfterAMixedWorkload() {
        Workload w = new Workload(12, T0);
        publish(w.add(150));
        awaitAll(w);

        Result r = maintenance.verify();

        assertThat(r.status()).isEqualTo("ok");
        assertThat(r.differences()).isEmpty();
        assertThat(r.events()).isEqualTo(w.eventIds.size());
        assertThat(r.live()).hasSize(2);
        assertThat(r.live().getFirst().rows()).isEqualTo(w.payments.size());
        assertThat(r.rebuilt().getFirst().sha256()).isEqualTo(r.live().getFirst().sha256());
        assertThat(r.rebuilt().get(1).sha256()).isEqualTo(r.live().get(1).sha256());
        assertThat(
                        count(
                                "SELECT COUNT(*) FROM information_schema.TABLES"
                                        + " WHERE TABLE_SCHEMA = DATABASE()"
                                        + " AND TABLE_NAME LIKE '%\\_rebuild'"))
                .isZero(); // shadow tables dropped
    }

    /** A damaged read model is reported row by row, then repaired by a rebuild. */
    @Test
    void verifyReportsDamageAndRebuildRepairsIt() {
        Workload w = new Workload(7, T0);
        publish(w.add(40));
        awaitAll(w);
        String victim = w.payments.iterator().next();
        jdbc.update(
                "UPDATE payment_read_model SET fee_amount = fee_amount + 1 WHERE payment_id = ?",
                Binary.bytes(PublicIds.decode(IdPrefix.PAYMENT, victim)));
        jdbc.update("DELETE FROM merchant_stats_15m ORDER BY bucket_start LIMIT 1");
        String nulled =
                PublicIds.encode(
                        IdPrefix.PAYMENT,
                        Binary.uuid(
                                jdbc.queryForObject(
                                        "SELECT payment_id FROM payment_read_model WHERE card_brand"
                                                + " IS NOT NULL AND payment_id <> ? LIMIT 1",
                                        byte[].class,
                                        Binary.bytes(PublicIds.decode(IdPrefix.PAYMENT, victim)))));
        jdbc.update(
                "UPDATE payment_read_model SET card_brand = NULL WHERE payment_id = ?",
                Binary.bytes(PublicIds.decode(IdPrefix.PAYMENT, nulled)));

        Result damaged = maintenance.verify();

        assertThat(damaged.status()).isEqualTo("differences");
        assertThat(damaged.differences())
                .extracting(Difference::table, Difference::kind)
                .containsExactlyInAnyOrder(
                        tuple("payment_read_model", "different"),
                        tuple("payment_read_model", "different"),
                        tuple("merchant_stats_15m", "only_in_rebuild"));
        assertThat(damaged.differences())
                .filteredOn(d -> d.kind().equals("different"))
                .extracting(d -> d.key().get("payment_id") + " " + d.columns())
                .containsExactlyInAnyOrder(
                        victim + " [fee_amount]", nulled + " [card_brand]"); // NULL-safe
        assertThat(damaged.live().getFirst().sha256())
                .isNotEqualTo(damaged.rebuilt().getFirst().sha256());

        assertThat(maintenance.rebuild().status()).isEqualTo("swapped");
        assertThat(maintenance.verify().status()).isEqualTo("ok");
    }

    /**
     * F12-k: a rebuild while events keep arriving. Nothing is lost across the swap: afterwards
     * every payment is there once, the counters add up, and verify agrees.
     */
    @Test
    void rebuildUnderLoadLosesNothing() throws Exception {
        Workload w = new Workload(99, T0);
        publish(w.add(120));
        awaitAll(w);
        var more = w.add(150);
        CompletableFuture<Void> load =
                CompletableFuture.runAsync(() -> {
                    for (int i = 0; i < more.size(); i += 10) {
                        publish(more.subList(i, Math.min(i + 10, more.size())));
                        sleep(15);
                    }
                });
        sleep(200); // the load is under way

        Result rebuild = maintenance.rebuild();

        load.get(60, TimeUnit.SECONDS);
        assertThat(rebuild.status()).isEqualTo("swapped");
        awaitAll(w);
        assertThat(count("SELECT COUNT(*) FROM payment_read_model")).isEqualTo(w.payments.size());
        assertThat(sum("SELECT SUM(created_count) FROM merchant_stats_15m"))
                .isEqualTo(w.payments.size());
        Result verify = maintenance.verify();
        assertThat(verify.status()).isEqualTo("ok");
        assertThat(verify.events()).isEqualTo(w.eventIds.size());
    }

    /** Verify while events keep arriving: the lock gives it a consistent cut, so no difference. */
    @Test
    void verifyUnderLoadSeesAConsistentCut() throws Exception {
        Workload w = new Workload(5, T0);
        publish(w.add(60));
        awaitAll(w);
        var more = w.add(150);
        CompletableFuture<Void> load =
                CompletableFuture.runAsync(() -> {
                    for (int i = 0; i < more.size(); i += 10) {
                        publish(more.subList(i, Math.min(i + 10, more.size())));
                        sleep(10);
                    }
                });
        sleep(150);

        Result r = maintenance.verify();

        load.get(60, TimeUnit.SECONDS);
        assertThat(r.status()).isEqualTo("ok");
        assertThat(r.differences()).isEmpty();
        awaitAll(w);
    }

    @Test
    void oneRunAtATime() {
        try (ProjectionLock.Session other = lock.open()) {
            assertThat(other.claim()).isTrue();
            assertThat(maintenance.verify().status()).isEqualTo("busy");
            assertThat(maintenance.rebuild().status()).isEqualTo("busy");
        }
        assertThat(maintenance.verify().status()).isEqualTo("ok"); // the claim was released
    }

    /** The claim is released for real: a different connection can take it after a run. */
    @Test
    void theClaimIsReleasedForOtherSessions() {
        try (ProjectionLock.Session first = lock.open();
                ProjectionLock.Session second = lock.open()) { // two different connections
            assertThat(first.claim()).isTrue();
            assertThat(second.claim()).isFalse();
            first.close(); // back to the pool, MySQL session still alive
            assertThat(second.claim()).isTrue();
        }
    }

    /**
     * §14.1 #2 inside a real rebuild: a consumer transaction holds seq N, uncommitted, while the
     * bulk replay reads N + 1. The rebuild's lock waits for it; the tail replays the gap; the event
     * is in the swapped-in table.
     */
    @Test
    void anEventCommittedLateDuringTheBulkReplayIsInTheRebuiltTable() throws Exception {
        TestPayment late = new TestPayment(2_000, T0);
        TestPayment early = new TestPayment(3_000, T0);
        try (Connection consumer = dataSource.getConnection()) {
            consumer.setAutoCommit(false);
            try (Statement st = consumer.createStatement()) {
                st.executeQuery("SELECT id FROM projection_lock WHERE id = 1 FOR SHARE").close();
            }
            archiveOn(consumer, late.created(CaptureMethod.AUTOMATIC)); // takes seq N, uncommitted
            publish(early.created(CaptureMethod.AUTOMATIC)); // N + 1, committed by the consumer
            await("N + 1 visible", () -> row(early.payment) != null);

            CompletableFuture<Result> rebuild = CompletableFuture.supplyAsync(maintenance::rebuild);
            sleep(1_000); // bulk done (two events); the rebuild now waits for our lock
            assertThat(rebuild).isNotDone();
            consumer.commit();
            assertThat(rebuild.get(30, TimeUnit.SECONDS).status()).isEqualTo("swapped");
        }
        assertThat(row(late.payment)).as("replayed from the gap").isNotNull();
        assertThat(row(early.payment)).isNotNull();
    }

    private void archiveOn(Connection c, EventEnvelope e) throws Exception {
        try (PreparedStatement st =
                c.prepareStatement(
                        "INSERT INTO event_log (event_id, topic, kafka_partition, kafka_offset,"
                                + " event_type, event_version, aggregate_id, merchant_id,"
                                + " occurred_at, received_at, payload)"
                                + " VALUES (?, 't', 0, 0, ?, ?, ?, ?, ?, ?, ?)")) {
            st.setBytes(1, Binary.bytes(PublicIds.decode(IdPrefix.EVENT, e.eventId())));
            st.setString(2, e.eventType());
            st.setInt(3, e.eventVersion());
            st.setBytes(4, Binary.bytes(Projector.paymentId(e)));
            st.setBytes(5, Binary.bytes(Projector.merchantId(e)));
            st.setTimestamp(6, Timestamp.from(e.occurredAt()));
            st.setTimestamp(7, Timestamp.from(e.occurredAt()));
            st.setBytes(8, CODEC.encode(e));
            st.executeUpdate();
        }
    }

    /** Every column counts: changing any one of them, alone, changes the table's checksum. */
    @Test
    void theChecksumSeesEveryColumn() {
        Workload w = new Workload(3, T0);
        publish(w.add(20));
        awaitAll(w);
        TransactionTemplate tx = new TransactionTemplate(transactions);
        for (String table : List.of(ProjectionConfig.LIVE_ROWS, ProjectionConfig.LIVE_STATS)) {
            String before = TableChecksum.of(jdbc, table).sha256();
            for (String column : TableChecksum.columns(jdbc, table)) {
                String type =
                        jdbc.queryForObject(
                                "SELECT column_type FROM information_schema.columns"
                                        + " WHERE table_schema = DATABASE() AND table_name = ?"
                                        + " AND column_name = ?",
                                String.class,
                                table,
                                column);
                tx.executeWithoutResult(status -> {
                    int changed =
                            jdbc.update(
                                    "UPDATE "
                                            + table
                                            + " SET "
                                            + column
                                            + " = "
                                            + otherValue(column, type)
                                            + " LIMIT 1");
                    assertThat(changed).as(table + "." + column).isEqualTo(1);
                    assertThat(TableChecksum.of(jdbc, table).sha256())
                            .as(table + "." + column)
                            .isNotEqualTo(before);
                    status.setRollbackOnly();
                });
            }
            assertThat(TableChecksum.of(jdbc, table).sha256()).isEqualTo(before);
        }
    }

    /** A value of the column's type that differs from the current one (NULL included). */
    private static String otherValue(String c, String type) {
        if (type.equals("tinyint(1)")) {
            return "NOT " + c;
        }
        if (type.startsWith("bigint") || type.startsWith("int")) {
            return "COALESCE(" + c + ", 0) + 1";
        }
        if (type.startsWith("binary")) {
            return "IF("
                    + c
                    + " = UNHEX(REPEAT('ab', 16)), UNHEX(REPEAT('cd', 16)),"
                    + " UNHEX(REPEAT('ab', 16)))";
        }
        if (type.startsWith("datetime")) {
            return "COALESCE(" + c + ", '2000-01-01') + INTERVAL 15 MINUTE";
        }
        if (type.startsWith("varchar") || type.startsWith("char")) {
            return "IF(" + c + " <=> 'ZZZ', 'ZZY', 'ZZZ')";
        }
        throw new IllegalStateException("no other value for " + c + " " + type);
    }

    /**
     * F12-l: while maintenance holds the lock, an event waits (it is not applied) and its age
     * grows; it is applied as soon as the lock is released.
     */
    @Test
    void eventsWaitWhileTheLockIsHeldAndTheirAgeShowsIt() {
        TestPayment p = new TestPayment(1_000, Instant.now());
        try (ProjectionLock.Session session = lock.open()) {
            session.claim();
            session.lockProjections();
            publish(p.created(CaptureMethod.AUTOMATIC));
            sleep(3_000);
            assertThat(row(p.payment)).as("held back by the lock").isNull();
        }
        await("applied after the lock", () -> row(p.payment) != null);
        double maxAge = meters.get("paystream.projection.event.age").timer().max(TimeUnit.SECONDS);
        assertThat(maxAge).isGreaterThan(2.0);
    }

    private void awaitAll(Workload w) {
        await(
                "all " + w.eventIds.size() + " events archived",
                () -> count("SELECT COUNT(*) FROM event_log") == w.eventIds.size());
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }
}
