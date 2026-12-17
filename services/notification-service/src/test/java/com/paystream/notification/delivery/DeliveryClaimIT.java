package com.paystream.notification.delivery;

import static org.assertj.core.api.Assertions.assertThat;

import com.paystream.events.EventEnvelope;
import com.paystream.notification.infrastructure.DeliveryStore;
import com.paystream.notification.infrastructure.DeliveryStore.Claimed;
import com.paystream.notification.infrastructure.DeliveryStore.Result;
import com.paystream.notification.support.AbstractDeliveryIT;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CyclicBarrier;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/** The claim (design §2.5): disjoint under concurrency, leases, lost results, stale writes. */
class DeliveryClaimIT extends AbstractDeliveryIT {

    @Autowired DeliveryStore store;
    @Autowired DeliveryWorker worker;

    @Test
    void twoSchedulersClaimDisjointRows() throws Exception {
        stubHook("/many");
        List<UUID> created = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            created.add(only(accepted(1)).id());
        }
        Instant now = clock.instant();
        CyclicBarrier start = new CyclicBarrier(2);
        CompletableFuture<List<Claimed>> a =
                CompletableFuture.supplyAsync(() -> claimAfter(start, now));
        CompletableFuture<List<Claimed>> b =
                CompletableFuture.supplyAsync(() -> claimAfter(start, now));

        List<UUID> ids = new ArrayList<>();
        a.get().forEach(c -> ids.add(c.deliveryId()));
        b.get().forEach(c -> ids.add(c.deliveryId()));
        assertThat(ids).doesNotHaveDuplicates().containsExactlyInAnyOrderElementsOf(created);
        assertThat(scheduler.claim(now)).as("nothing left to claim").isEmpty();
    }

    private List<Claimed> claimAfter(CyclicBarrier barrier, Instant now) {
        try {
            barrier.await();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
        return scheduler.claim(now);
    }

    /**
     * A worker that never reports back (crash): the lease expires, the lost attempt is recorded,
     * the delivery is sent again; the lost worker's late result is refused.
     */
    @Test
    void anExpiredLeaseIsRecordedAndTheDeliveryIsSentAgain() {
        stubHook("/lost");
        EventEnvelope event = accepted(1);
        Instant t0 = clock.instant();
        List<Claimed> claimed = scheduler.claim(t0); // and no worker: it "crashed"
        assertThat(claimed).singleElement().satisfies(c -> assertThat(c.attempt()).isEqualTo(1));
        Claimed lost = claimed.getFirst();

        clock.advance(Duration.ofSeconds(29));
        assertThat(scheduler.claim(clock.instant())).as("the lease still holds").isEmpty();
        clock.advance(Duration.ofSeconds(2));
        List<Claimed> again = scheduler.claim(clock.instant()); // attempt 2, still in flight
        assertThat(again).singleElement().satisfies(c -> assertThat(c.attempt()).isEqualTo(2));
        assertThat(attempts(lost.deliveryId()))
                .singleElement()
                .satisfies(a -> {
                    assertThat(a.attempt()).isEqualTo(1);
                    assertThat(a.errorKind()).isEqualTo("lease_expired");
                    assertThat(a.startedAt()).isEqualTo(t0);
                });

        // The crashed worker wakes up while attempt 2 is in flight: its result is refused (the
        // row is IN_FLIGHT, but for attempt 2) and its job is gone.
        Instant now = clock.instant();
        assertThat(
                        store.record(
                                new Result(
                                        lost.deliveryId(),
                                        1,
                                        t0,
                                        5,
                                        500,
                                        "http_status",
                                        now,
                                        null,
                                        false,
                                        now)))
                .isFalse();
        worker.deliver(lost);
        assertThat(STUB.received("/lost")).isEmpty();
        Delivery inFlight = only(event);
        assertThat(inFlight.status()).isEqualTo("IN_FLIGHT");
        assertThat(inFlight.attempts()).isEqualTo(2);

        // attempt 2's own worker finishes normally
        worker.deliver(again.getFirst());
        assertThat(STUB.received("/lost")).hasSize(1);
        Delivery d = only(event);
        assertThat(d.status()).isEqualTo("SUCCEEDED");
        assertThat(attempts(d.id()))
                .extracting(Attempt::errorKind)
                .containsExactly("lease_expired", null);
    }

    @Test
    void aLeaseLostOnTheLastAttemptMakesTheDeliveryDead() {
        stubHook("/last");
        EventEnvelope event = accepted(1);
        Delivery d = only(event);
        Instant t0 = clock.instant();
        jdbc.update(
                "UPDATE webhook_deliveries SET status = 'IN_FLIGHT', attempts = 11,"
                        + " next_attempt_at = NULL, lease_until = ? WHERE id = ?",
                java.sql.Timestamp.from(t0.minusSeconds(1)),
                com.paystream.notification.infrastructure.Binary.bytes(d.id()));

        assertThat(scheduler.claim(t0)).isEmpty();
        Delivery dead = only(event);
        assertThat(dead.status()).isEqualTo("DEAD");
        assertThat(dead.deadReason()).isEqualTo("schedule_exhausted");
        assertThat(attempts(d.id()))
                .singleElement()
                .satisfies(a -> {
                    assertThat(a.attempt()).isEqualTo(11);
                    assertThat(a.errorKind()).isEqualTo("lease_expired");
                });
        assertThat(STUB.received("/last")).isEmpty();
    }

    /** A redelivery is outside the schedule: its lost result means "send it again", not DEAD. */
    @Test
    void aRedeliveryWhoseLeaseIsLostIsSentAgainEvenAfterTheLastScheduledAttempt() {
        stubHook("/re-lost");
        EventEnvelope event = accepted(1);
        Delivery d = only(event);
        Instant t0 = clock.instant();
        jdbc.update(
                "UPDATE webhook_deliveries SET status = 'IN_FLIGHT', attempts = 12, redelivery ="
                        + " TRUE, next_attempt_at = NULL, lease_until = ? WHERE id = ?",
                java.sql.Timestamp.from(t0.minusSeconds(1)),
                com.paystream.notification.infrastructure.Binary.bytes(d.id()));

        assertThat(scheduler.claim(t0))
                .singleElement()
                .satisfies(c -> assertThat(c.attempt()).isEqualTo(13));
        assertThat(attempts(d.id()))
                .singleElement()
                .satisfies(a -> assertThat(a.errorKind()).isEqualTo("lease_expired"));
        assertThat(
                        jdbc.queryForObject(
                                "SELECT redelivery FROM webhook_delivery_attempts WHERE delivery_id"
                                        + " = ?",
                                Boolean.class,
                                com.paystream.notification.infrastructure.Binary.bytes(d.id())))
                .as("the lost attempt is logged as the redelivery it was")
                .isTrue();
    }

    @Test
    void aClaimGivenBackDoesNotSpendAnAttempt() {
        stubHook("/back");
        EventEnvelope event = accepted(1);
        Instant now = clock.instant();
        Claimed c = scheduler.claim(now).getFirst();
        assertThat(store.unclaim(c, now)).isTrue();
        assertThat(store.unclaim(c, now)).as("only once").isFalse();
        Delivery d = only(event);
        assertThat(d.status()).isEqualTo("PENDING");
        assertThat(d.attempts()).isZero();
        Set<UUID> again = new HashSet<>();
        scheduler
                .claim(now)
                .forEach(x -> {
                    assertThat(x.attempt()).isEqualTo(1);
                    again.add(x.deliveryId());
                });
        assertThat(again).containsExactly(d.id());
    }
}
