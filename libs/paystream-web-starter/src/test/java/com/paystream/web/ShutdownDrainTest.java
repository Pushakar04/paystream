package com.paystream.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

class ShutdownDrainTest {

    @Test
    void itIsStoppedBeforeEveryOtherLifecycleBean() {
        assertThat(new ShutdownDrain(Duration.ZERO).getPhase()).isEqualTo(Integer.MAX_VALUE);
    }

    @Test
    void theCallbackComesOnlyAfterTheDelayAndDoesNotBlockTheCaller() throws Exception {
        ShutdownDrain drain = new ShutdownDrain(Duration.ofMillis(300));
        drain.start();
        CountDownLatch done = new CountDownLatch(1);

        long start = System.nanoTime();
        drain.stop(done::countDown);
        long returnedAfter = System.nanoTime() - start;

        assertThat(drain.isRunning()).isFalse();
        assertThat(Duration.ofNanos(returnedAfter)).isLessThan(Duration.ofMillis(100));
        assertThat(done.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(Duration.ofNanos(System.nanoTime() - start))
                .isGreaterThanOrEqualTo(Duration.ofMillis(300));
    }

    @Test
    void zeroMeansNoPause() {
        ShutdownDrain drain = new ShutdownDrain(Duration.ZERO);
        boolean[] called = {false};
        drain.stop(() -> called[0] = true);
        assertThat(called[0]).isTrue();
    }

    @Test
    void aNegativeDelayIsRejectedAtStartup() {
        assertThatThrownBy(() -> new ShutdownDrain(Duration.ofSeconds(-1)))
                .isInstanceOf(IllegalStateException.class);
    }
}
