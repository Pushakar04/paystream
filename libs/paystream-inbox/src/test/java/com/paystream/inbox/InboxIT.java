package com.paystream.inbox;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.paystream.common.id.IdPrefix;
import com.paystream.common.id.PublicIds;
import com.paystream.test.containers.MySqlContainerConfig;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** Decision P7-4 against real MySQL: the guarantees come from InnoDB, so mocks prove nothing. */
@SpringBootTest(
        classes = InboxTestApplication.class,
        properties = "paystream.inbox.purge-enabled=true")
@Import(MySqlContainerConfig.class)
class InboxIT {

    private static final String GROUP = "payment-service-saga";

    @Autowired Inbox inbox;
    @Autowired InboxPurgeJob purgeJob;
    @Autowired JdbcTemplate jdbc;
    @Autowired PlatformTransactionManager transactionManager;
    @Autowired MeterRegistry meters;

    TransactionTemplate tx;

    @BeforeEach
    void setUp() {
        tx = new TransactionTemplate(transactionManager);
        jdbc.update("DELETE FROM processed_events");
    }

    @Test
    void theSameEventIsFirstOnlyOnce() {
        String event = PublicIds.newId(IdPrefix.EVENT);

        assertThat(firstTime(GROUP, event)).isTrue();
        assertThat(firstTime(GROUP, event)).isFalse();
        assertThat(firstTime(GROUP, event)).isFalse();

        assertThat(count()).isEqualTo(1);
        assertThat(meters.counter("paystream.inbox.duplicates", "group", GROUP).count())
                .isGreaterThanOrEqualTo(2);
    }

    /** Each consumer group processes every event once: the key is (group, event). */
    @Test
    void anotherGroupProcessesTheSameEventIndependently() {
        String event = PublicIds.newId(IdPrefix.EVENT);

        assertThat(firstTime(GROUP, event)).isTrue();
        assertThat(firstTime("ledger-service", event)).isTrue();
    }

    /** The record and the effect commit together: a rolled-back effect leaves no record. */
    @Test
    void aRolledBackTransactionLeavesNoRecord() {
        String event = PublicIds.newId(IdPrefix.EVENT);

        tx.executeWithoutResult(status -> {
            assertThat(inbox.firstTime(GROUP, event)).isTrue();
            status.setRollbackOnly(); // e.g. the saga step failed after the inbox insert
        });

        assertThat(firstTime(GROUP, event)).isTrue(); // so the redelivery is applied
    }

    /** After a duplicate, the caller's transaction is still usable (statement-level rollback). */
    @Test
    void theTransactionSurvivesADuplicate() {
        String event = PublicIds.newId(IdPrefix.EVENT);
        String other = PublicIds.newId(IdPrefix.EVENT);
        firstTime(GROUP, event);

        tx.executeWithoutResult(status -> {
            assertThat(inbox.firstTime(GROUP, event)).isFalse();
            assertThat(inbox.firstTime(GROUP, other)).isTrue();
        });

        assertThat(count()).isEqualTo(2);
    }

    @Test
    void outsideATransactionItIsRefused() {
        String event = PublicIds.newId(IdPrefix.EVENT);

        assertThatThrownBy(() -> inbox.firstTime(GROUP, event))
                .isInstanceOf(IllegalTransactionStateException.class);
        assertThat(count()).isZero();
    }

    @Test
    void invalidInputIsRefused() {
        assertThatThrownBy(() -> firstTime(GROUP, PublicIds.newId(IdPrefix.PAYMENT)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> firstTime("a group with spaces", PublicIds.newId(IdPrefix.EVENT)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    /**
     * Two instances get the same event during a rebalance. The second INSERT waits for the first
     * transaction; once it commits, the second sees a duplicate.
     */
    @Test
    void concurrentDuplicatesWhenTheFirstCommits() throws Exception {
        String event = PublicIds.newId(IdPrefix.EVENT);
        Race race = race(event, false);

        assertThat(race.first()).isTrue();
        assertThat(race.second()).isFalse();
        assertThat(count()).isEqualTo(1);
    }

    /** ...and if the first rolls back (its effect failed), the second applies the event. */
    @Test
    void concurrentDuplicatesWhenTheFirstRollsBack() throws Exception {
        String event = PublicIds.newId(IdPrefix.EVENT);
        Race race = race(event, true);

        assertThat(race.first()).isTrue();
        assertThat(race.second()).isTrue();
        assertThat(count()).isEqualTo(1);
    }

    @Test
    void purgeDeletesOnlyRecordsOlderThanTheRetention() {
        String fresh = PublicIds.newId(IdPrefix.EVENT);
        firstTime(GROUP, fresh);
        for (int i = 0; i < 3; i++) {
            jdbc.update(
                    "INSERT INTO processed_events VALUES (?, ?, NOW(6) - INTERVAL 15 DAY)",
                    GROUP,
                    Inbox.bytes(PublicIds.decode(IdPrefix.EVENT, PublicIds.newId(IdPrefix.EVENT))));
        }
        jdbc.update(
                "INSERT INTO processed_events VALUES (?, ?, NOW(6) - INTERVAL 13 DAY)",
                GROUP,
                Inbox.bytes(PublicIds.decode(IdPrefix.EVENT, PublicIds.newId(IdPrefix.EVENT))));

        assertThat(purgeJob.purge()).isEqualTo(3);
        assertThat(count()).isEqualTo(2);
        assertThat(firstTime(GROUP, fresh)).isFalse(); // still deduplicated
    }

    @Test
    void purgeWorksInBatches() {
        var small =
                new InboxPurgeJob(
                        jdbc,
                        new InboxProperties(
                                true,
                                java.time.Duration.ofDays(14),
                                java.time.Duration.ofHours(1),
                                2,
                                100),
                        meters);
        for (int i = 0; i < 5; i++) {
            jdbc.update(
                    "INSERT INTO processed_events VALUES (?, ?, NOW(6) - INTERVAL 20 DAY)",
                    GROUP,
                    Inbox.bytes(PublicIds.decode(IdPrefix.EVENT, PublicIds.newId(IdPrefix.EVENT))));
        }

        assertThat(small.purge()).isEqualTo(5);
        assertThat(count()).isZero();
    }

    @Test
    void thePurgeJobIsScheduledWithTheContext() {
        assertThat(purgeJob.isRunning()).isTrue();
    }

    private record Race(boolean first, boolean second) {}

    private Race race(String event, boolean firstRollsBack) throws Exception {
        CountDownLatch firstInserted = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CompletableFuture<Boolean> first =
                CompletableFuture.supplyAsync(() ->
                        tx.execute(status -> {
                            boolean result = inbox.firstTime(GROUP, event);
                            firstInserted.countDown();
                            await(release);
                            if (firstRollsBack) {
                                status.setRollbackOnly();
                            }
                            return result;
                        }));
        assertThat(firstInserted.await(10, TimeUnit.SECONDS)).isTrue();
        CompletableFuture<Boolean> second =
                CompletableFuture.supplyAsync(() -> tx.execute(s -> inbox.firstTime(GROUP, event)));

        Thread.sleep(300); // the second INSERT is now waiting on the first's row lock
        assertThat(second).isNotDone();
        release.countDown();

        return new Race(first.get(10, TimeUnit.SECONDS), second.get(10, TimeUnit.SECONDS));
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(10, TimeUnit.SECONDS)) {
                throw new IllegalStateException("not released");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    private boolean firstTime(String group, String event) {
        return Boolean.TRUE.equals(tx.execute(s -> inbox.firstTime(group, event)));
    }

    private int count() {
        return jdbc.queryForObject("SELECT COUNT(*) FROM processed_events", Integer.class);
    }
}
