package com.paystream.merchant.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.paystream.common.error.ErrorCode;
import com.paystream.common.error.PaystreamException;
import org.junit.jupiter.api.Test;

class PasswordPolicyTest {

    @Test
    void enforcesLengthInCodePoints() {
        assertThatCode(() -> PasswordPolicy.check("a".repeat(12))).doesNotThrowAnyException();
        assertThatCode(() -> PasswordPolicy.check("a".repeat(128))).doesNotThrowAnyException();
        assertThatThrownBy(() -> PasswordPolicy.check("a".repeat(11)))
                .isInstanceOf(PaystreamException.class)
                .extracting(e -> ((PaystreamException) e).errorCode())
                .isEqualTo(ErrorCode.VALIDATION_FAILED);
        assertThatThrownBy(() -> PasswordPolicy.check("a".repeat(129)))
                .isInstanceOf(PaystreamException.class);
        assertThatThrownBy(() -> PasswordPolicy.check(null)).isInstanceOf(PaystreamException.class);
    }

    @Test
    void unicodePasswordsAreMeasuredAsTheUserSeesThem() {
        String twelveEmoji = "🔒".repeat(12); // 24 UTF-16 chars, 12 code points
        assertThatCode(() -> PasswordPolicy.check(twelveEmoji)).doesNotThrowAnyException();
        assertThatThrownBy(() -> PasswordPolicy.check("🔒".repeat(11)))
                .isInstanceOf(PaystreamException.class);
        assertThatCode(() -> PasswordPolicy.check("नमस्ते दुनिया मेरा पासवर्ड"))
                .doesNotThrowAnyException();
    }

    @Test
    void argon2HashVerifiesAndDummyPathAlwaysFails() {
        PasswordHasher hasher = new PasswordHasher(2, 2_000);
        String hash = hasher.hash("correct horse battery staple");

        assertThat(hash).startsWith("{argon2}$argon2id$v=19$m=19456,t=2,p=1$");
        assertThat(hasher.matches("correct horse battery staple", hash)).isTrue();
        assertThat(hasher.matches("correct horse battery stapler", hash)).isFalse();
        assertThat(hasher.matchesDummy("anything")).isFalse();
    }
}
