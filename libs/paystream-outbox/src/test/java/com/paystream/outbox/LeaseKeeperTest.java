package com.paystream.outbox;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.util.OptionalLong;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;

class LeaseKeeperTest {

    private static final Duration TTL = Duration.ofSeconds(10);

    private final RelayLease lease = mock(RelayLease.class);
    private final AtomicLong now = new AtomicLong(1_000);
    private final LeaseKeeper keeper = new LeaseKeeper(lease, "me", TTL, now::get);

    @Test
    void winningTheLeaseGivesAFenceWithTheToken() {
        when(lease.tryAcquire("me", TTL)).thenReturn(OptionalLong.of(42));

        keeper.tick();

        assertThat(keeper.fence()).contains(new Fence("me", 42));
    }

    @Test
    void someoneElseHoldingItMeansNoFence() {
        when(lease.tryAcquire("me", TTL)).thenReturn(OptionalLong.empty());

        keeper.tick();

        assertThat(keeper.fence()).isEmpty();
    }

    @Test
    void leadershipEndsLocallyAtTtlMeasuredFromBeforeTheAttempt() {
        when(lease.tryAcquire("me", TTL)).thenReturn(OptionalLong.of(1));
        keeper.tick();

        now.addAndGet(TTL.toNanos() - 1);
        assertThat(keeper.isLeader()).isTrue();
        now.addAndGet(1);
        assertThat(keeper.isLeader()).isFalse();
    }

    @Test
    void aSlowAcquireShortensLocalValidityRatherThanExtendingIt() {
        // The database set its expiry while the statement ran; counting our TTL from after the
        // call would let us believe we lead longer than the database does.
        Duration slow = Duration.ofSeconds(4);
        when(lease.tryAcquire("me", TTL))
                .thenAnswer(inv -> {
                    now.addAndGet(slow.toNanos());
                    return OptionalLong.of(1);
                });
        keeper.tick();

        now.addAndGet(TTL.minus(slow).toNanos());

        assertThat(keeper.isLeader()).isFalse();
    }

    @Test
    void aDatabaseErrorKeepsTheLeaseUntilItExpiresLocally() {
        when(lease.tryAcquire("me", TTL)).thenReturn(OptionalLong.of(1));
        keeper.tick();
        when(lease.tryAcquire("me", TTL)).thenThrow(new DataAccessResourceFailureException("down"));

        now.addAndGet(TTL.toNanos() / 2);
        keeper.tick();
        assertThat(keeper.isLeader()).isTrue();

        now.addAndGet(TTL.toNanos() / 2);
        assertThat(keeper.isLeader()).isFalse();
    }

    @Test
    void beingFencedOutDropsLeadershipImmediately() {
        when(lease.tryAcquire("me", TTL)).thenReturn(OptionalLong.of(1));
        keeper.tick();

        keeper.lost();

        assertThat(keeper.fence()).isEmpty();
    }

    @Test
    void releaseGivesTheLeaseBackOnlyIfHeld() {
        keeper.release();
        verify(lease, never()).release(any());

        when(lease.tryAcquire("me", TTL)).thenReturn(OptionalLong.of(1));
        keeper.tick();
        keeper.release();

        verify(lease).release("me");
        assertThat(keeper.isLeader()).isFalse();
    }
}
