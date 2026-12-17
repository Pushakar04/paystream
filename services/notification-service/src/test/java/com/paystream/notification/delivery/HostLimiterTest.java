package com.paystream.notification.delivery;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class HostLimiterTest {

    @Test
    void aSlowHostUsesItsOwnPermitsOnly() {
        HostLimiter limiter = new HostLimiter(5, 50);
        List<HostLimiter.Permit> slow = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            slow.add(limiter.tryAcquire("slow.example.com"));
        }
        assertThat(slow).doesNotContainNull();
        assertThat(limiter.tryAcquire("SLOW.example.com")).as("same host, any case").isNull();
        assertThat(limiter.tryAcquire("fast.example.com")).as("another host").isNotNull();
        assertThat(limiter.available()).isEqualTo(44);

        slow.getFirst().close();
        slow.getFirst().close(); // idempotent: a double close must not mint a permit
        assertThat(limiter.available()).isEqualTo(45);
        assertThat(limiter.tryAcquire("slow.example.com")).isNotNull();
        assertThat(limiter.tryAcquire("slow.example.com")).isNull();
    }

    @Test
    void theTotalCapsEveryone() {
        HostLimiter limiter = new HostLimiter(2, 3);
        assertThat(limiter.tryAcquire("a")).isNotNull();
        assertThat(limiter.tryAcquire("a")).isNotNull();
        assertThat(limiter.tryAcquire("b")).isNotNull();
        assertThat(limiter.tryAcquire("c")).as("total reached").isNull();
        assertThat(limiter.available()).isZero();
    }
}
