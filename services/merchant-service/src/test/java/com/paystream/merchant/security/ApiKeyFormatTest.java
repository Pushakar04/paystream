package com.paystream.merchant.security;

import static org.assertj.core.api.Assertions.assertThat;

import com.paystream.merchant.domain.ApiKey;
import java.util.HashSet;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

class ApiKeyFormatTest {

    @ParameterizedTest
    @EnumSource(ApiKey.Mode.class)
    void generatedKeyParsesBackToItsParts(ApiKey.Mode mode) {
        ApiKeyFormat.GeneratedKey key = ApiKeyFormat.generate(mode);

        assertThat(key.plaintext())
                .hasSize(ApiKeyFormat.KEY_LENGTH)
                .startsWith("ps_" + mode.lower() + "_");
        assertThat(ApiKeyFormat.parse(key.plaintext())).contains(key.parts());
        assertThat(key.parts().prefix()).hasSize(12);
        assertThat(key.parts().secret()).hasSize(43);
    }

    @Test
    void secretsAndPrefixesAreUnique() {
        Set<String> prefixes = new HashSet<>();
        Set<String> secrets = new HashSet<>();
        for (int i = 0; i < 1_000; i++) {
            ApiKeyFormat.GeneratedKey key = ApiKeyFormat.generate(ApiKey.Mode.TEST);
            prefixes.add(key.parts().prefix());
            secrets.add(key.parts().secret());
        }
        assertThat(prefixes).hasSize(1_000);
        assertThat(secrets).hasSize(1_000);
    }

    @Test
    void secretContainingUnderscoreStillParses() {
        // Positional parsing: base64url uses '_' and '-', so split("_") would break. Generate
        // until we hit a secret with '_' (≈ 50% of keys have one).
        ApiKeyFormat.GeneratedKey key;
        do {
            key = ApiKeyFormat.generate(ApiKey.Mode.LIVE);
        } while (!key.parts().secret().contains("_"));
        assertThat(ApiKeyFormat.parse(key.plaintext())).contains(key.parts());
    }

    @Test
    void checksumRejectsEverySingleCharacterChange() {
        String key = ApiKeyFormat.generate(ApiKey.Mode.TEST).plaintext();
        for (int i = 8; i < key.length(); i++) { // after "ps_test_"
            if (i == 20) {
                continue; // the separator
            }
            char replacement = key.charAt(i) == 'A' ? 'B' : 'A';
            String typo = key.substring(0, i) + replacement + key.substring(i + 1);
            assertThat(ApiKeyFormat.parse(typo)).as("change at %d", i).isEmpty();
        }
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "",
                "ps_test_",
                "sk_test_4K7QZ2M9XWAB_aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaAAAAAA",
                "ps_prod_4K7QZ2M9XWAB_aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaAAAAAA",
                "ps_test_4K7QZ2M9XWAI_aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaAAAAAA",
            })
    void rejectsMalformedKeys(String key) {
        assertThat(ApiKeyFormat.parse(key)).isEmpty();
    }

    @Test
    void rejectsNullAndModeSwap() {
        assertThat(ApiKeyFormat.parse(null)).isEmpty();
        String key = ApiKeyFormat.generate(ApiKey.Mode.TEST).plaintext();
        // A test key relabelled as live fails the checksum: mode is covered by it.
        assertThat(ApiKeyFormat.parse(key.replace("ps_test_", "ps_live_"))).isEmpty();
    }

    @Test
    void toStringNeverContainsTheSecret() {
        ApiKeyFormat.GeneratedKey key = ApiKeyFormat.generate(ApiKey.Mode.TEST);
        assertThat(key.toString()).doesNotContain(key.parts().secret());
        assertThat(key.parts().toString()).doesNotContain(key.parts().secret());
    }
}
