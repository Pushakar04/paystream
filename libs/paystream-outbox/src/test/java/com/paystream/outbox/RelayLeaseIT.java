package com.paystream.outbox;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.OptionalLong;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;

/** The lease and its fencing token on a real MySQL (design §2.5). */
class RelayLeaseIT extends AbstractOutboxIT {

    private static final Duration TTL = Duration.ofSeconds(10);
    private static final Duration SHORT = Duration.ofMillis(300);

    @Test
    void oneOwnerAtATimeAndRenewalKeepsTheToken() {
        RelayLease lease = new RelayLease(dataSource);

        OptionalLong a = lease.tryAcquire("a", TTL);
        OptionalLong b = lease.tryAcquire("b", TTL);
        OptionalLong aAgain = lease.tryAcquire("a", TTL);

        assertThat(a).hasValue(1);
        assertThat(b).isEmpty();
        assertThat(aAgain).hasValue(1);
    }

    @Test
    void anExpiredLeaseIsTakenOverWithANewToken() throws InterruptedException {
        RelayLease lease = new RelayLease(dataSource);
        assertThat(lease.tryAcquire("a", SHORT)).hasValue(1);

        Thread.sleep(SHORT.plusMillis(200));

        assertThat(lease.tryAcquire("b", TTL)).hasValue(2);
        assertThat(lease.tryAcquire("a", TTL)).isEmpty();
    }

    @Test
    void retakingYourOwnExpiredLeaseAlsoBumpsTheToken() throws InterruptedException {
        // Someone else may have held it in between: old in-flight writes must not count.
        RelayLease lease = new RelayLease(dataSource);
        assertThat(lease.tryAcquire("a", SHORT)).hasValue(1);

        Thread.sleep(SHORT.plusMillis(200));

        assertThat(lease.tryAcquire("a", TTL)).hasValue(2);
    }

    @Test
    void aFormerLeaderCannotMarkRowsTheNewLeaderOwns() throws InterruptedException {
        write(List.of(TestEvents.paymentCreated("pay_x", 1)));
        long id = repository.findPending(10).get(0).id();
        RelayLease lease = new RelayLease(dataSource);
        long oldToken = lease.tryAcquire("a", SHORT).getAsLong();
        Thread.sleep(SHORT.plusMillis(200)); // "a" pauses (GC) past its lease
        long newToken = lease.tryAcquire("b", TTL).getAsLong();

        assertThat(repository.markPublished(List.of(id), new Fence("a", oldToken))).isEmpty();
        assertThat(repository.recordFailure(id, "x", new Fence("a", oldToken))).isEmpty();
        assertThat(pending()).isEqualTo(1);

        assertThat(repository.markPublished(List.of(id), new Fence("b", newToken))).hasValue(1);
        assertThat(pending()).isZero();
    }

    @Test
    void releaseLetsTheNextInstanceTakeOverAtOnce() {
        RelayLease lease = new RelayLease(dataSource);
        assertThat(lease.tryAcquire("a", TTL)).hasValue(1);

        lease.release("a");

        assertThat(lease.tryAcquire("b", TTL)).hasValue(2);
    }

    @Test
    void releaseByANonOwnerChangesNothing() {
        RelayLease lease = new RelayLease(dataSource);
        lease.tryAcquire("a", TTL);

        lease.release("b");

        assertThat(lease.tryAcquire("b", TTL)).isEmpty();
    }

    @Test
    void concurrentAttemptsElectExactlyOneLeader() throws Exception {
        int instances = 8;
        ExecutorService pool = Executors.newFixedThreadPool(instances);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<OptionalLong>> results = new ArrayList<>();
        for (int i = 0; i < instances; i++) {
            String owner = "instance-" + i;
            RelayLease lease = new RelayLease(dataSource);
            Callable<OptionalLong> attempt =
                    () -> {
                        start.await();
                        return lease.tryAcquire(owner, TTL);
                    };
            results.add(pool.submit(attempt));
        }
        start.countDown();
        int winners = 0;
        for (Future<OptionalLong> f : results) {
            if (f.get().isPresent()) {
                winners++;
            }
        }
        pool.shutdown();

        assertThat(winners).isEqualTo(1);
    }
}
