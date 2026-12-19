package com.paystream.reporting.it;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

import com.paystream.common.id.IdPrefix;
import com.paystream.common.id.PublicIds;
import com.paystream.events.payment.CaptureMethod;
import com.paystream.reporting.infrastructure.Binary;
import com.paystream.reporting.ops.ProjectionMaintenance;
import com.paystream.reporting.ops.ProjectionMaintenance.Result;
import com.paystream.reporting.ops.TableChecksum.Difference;
import com.paystream.reporting.projection.ProjectionLock;
import com.paystream.reporting.support.AbstractReportingIT;
import com.paystream.reporting.support.TestPayment;
import com.paystream.reporting.support.Workload;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Instant;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/** Verify and rebuild against the running consumer (phase-12 §2.10, §14; F12-i, F12-k, F12-l). */
class RebuildIT extends AbstractReportingIT {

    static final Instant T0 = Instant.parse("2026-12-01T00:00:00Z");

    @Autowired ProjectionMaintenance maintenance;
    @Autowired ProjectionLock lock;
    @Autowired MeterRegistry meters;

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

        Result damaged = maintenance.verify();

        assertThat(damaged.status()).isEqualTo("differences");
        assertThat(damaged.differences())
                .extracting(Difference::table, Difference::kind)
                .containsExactlyInAnyOrder(
                        tuple("payment_read_model", "different"),
                        tuple("merchant_stats_15m", "only_in_rebuild"));
        Difference fee = damaged.differences().getFirst();
        assertThat(fee.key()).containsEntry("payment_id", victim);
        assertThat(fee.columns()).containsExactly("fee_amount");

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
