package com.paystream.merchant.domain;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class MerchantUserTest {

    private final Instant now = Instant.parse("2026-12-14T09:00:00Z");

    @Test
    void locksOnEveryFifthConsecutiveFailure() {
        MerchantUser user = new MerchantUser(UUID.randomUUID(), "a@b.c", "h", Role.OWNER, now);
        for (int i = 1; i <= 4; i++) {
            assertThat(user.recordFailedLogin(now)).isFalse();
        }
        assertThat(user.recordFailedLogin(now)).isTrue();
        assertThat(user.isLocked(now)).isTrue();
        assertThat(user.isLocked(now.plus(Duration.ofMinutes(1)))).isFalse();
    }

    @Test
    void lockDurationDoublesUpToFifteenMinutes() {
        assertThat(MerchantUser.lockDuration(1)).isEqualTo(Duration.ofMinutes(1));
        assertThat(MerchantUser.lockDuration(2)).isEqualTo(Duration.ofMinutes(2));
        assertThat(MerchantUser.lockDuration(3)).isEqualTo(Duration.ofMinutes(4));
        assertThat(MerchantUser.lockDuration(4)).isEqualTo(Duration.ofMinutes(8));
        assertThat(MerchantUser.lockDuration(5)).isEqualTo(Duration.ofMinutes(15));
        assertThat(MerchantUser.lockDuration(1_000)).isEqualTo(Duration.ofMinutes(15));
    }

    @Test
    void successResetsTheCounter() {
        MerchantUser user = new MerchantUser(UUID.randomUUID(), "a@b.c", "h", Role.OWNER, now);
        user.recordFailedLogin(now);
        user.recordFailedLogin(now);
        user.recordSuccessfulLogin(now);
        assertThat(user.getFailedLoginCount()).isZero();
        assertThat(user.getLastLoginAt()).isEqualTo(now);
    }
}
