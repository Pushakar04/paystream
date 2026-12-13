package com.paystream.merchant.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Base64;
import java.util.Map;
import org.junit.jupiter.api.Test;

class ApiKeyHasherTest {

    private static final String PEPPER_1 = Base64.getEncoder().encodeToString(new byte[32]);
    private static final String PEPPER_2 =
            Base64.getEncoder().encodeToString("another-32-byte-pepper-for-tests".getBytes());

    private final ApiKeyHasher hasher = new ApiKeyHasher(Map.of(1, PEPPER_1, 2, PEPPER_2), 2);

    @Test
    void hashIsDeterministicHexPerPepperVersion() {
        String h1 = hasher.hash("secret", 2);
        assertThat(h1).hasSize(64).matches("[0-9a-f]{64}").isEqualTo(hasher.hash("secret", 2));
        assertThat(hasher.hash("secret", 1)).isNotEqualTo(h1);
    }

    @Test
    void matchesUsesTheStoredPepperVersion() {
        String storedWithOldPepper = hasher.hash("secret", 1);
        assertThat(hasher.matches("secret", storedWithOldPepper, 1)).isTrue();
        assertThat(hasher.matches("secret", storedWithOldPepper, 2)).isFalse();
        assertThat(hasher.matches("Secret", storedWithOldPepper, 1)).isFalse();
    }

    @Test
    void refusesWeakOrMissingConfiguration() {
        String shortPepper = Base64.getEncoder().encodeToString(new byte[16]);
        assertThatThrownBy(() -> new ApiKeyHasher(Map.of(1, shortPepper), 1))
                .hasMessageContaining("at least 32 bytes");
        assertThatThrownBy(() -> new ApiKeyHasher(Map.of(1, PEPPER_1), 2))
                .hasMessageContaining("current version 2");
    }
}
