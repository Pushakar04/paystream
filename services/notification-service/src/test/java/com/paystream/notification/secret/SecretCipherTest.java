package com.paystream.notification.secret;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.paystream.notification.secret.SecretCipher.SecretUnreadableException;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import org.junit.jupiter.api.Test;

class SecretCipherTest {

    static final String KEY = key('A');
    static final byte[] ENDPOINT_A = "endpoint-a-16byt".getBytes(StandardCharsets.UTF_8);
    static final byte[] ENDPOINT_B = "endpoint-b-16byt".getBytes(StandardCharsets.UTF_8);

    final SecretCipher cipher = new SecretCipher(KEY, "k1");

    @Test
    void roundTrip() {
        String secret = Secrets.generate();
        byte[] stored = cipher.encrypt(secret, ENDPOINT_A);
        assertThat(cipher.decrypt(stored, "k1", ENDPOINT_A)).isEqualTo(secret);
        // nonce 12 + "whsec_" + 43 chars + tag 16, inside the VARBINARY(128) column
        assertThat(stored.length).isEqualTo(12 + 49 + 16).isLessThanOrEqualTo(128);
    }

    @Test
    void theSameSecretEncryptsDifferentlyEachTime() {
        String secret = Secrets.generate();
        assertThat(cipher.encrypt(secret, ENDPOINT_A))
                .isNotEqualTo(cipher.encrypt(secret, ENDPOINT_A)); // a fresh nonce per encryption
    }

    @Test
    void aCiphertextCopiedToAnotherEndpointDoesNotDecrypt() {
        byte[] stored = cipher.encrypt(Secrets.generate(), ENDPOINT_A);
        assertThatThrownBy(() -> cipher.decrypt(stored, "k1", ENDPOINT_B))
                .isInstanceOf(SecretUnreadableException.class);
    }

    @Test
    void tamperingIsDetected() {
        byte[] stored = cipher.encrypt(Secrets.generate(), ENDPOINT_A);
        stored[20] ^= 1;
        assertThatThrownBy(() -> cipher.decrypt(stored, "k1", ENDPOINT_A))
                .isInstanceOf(SecretUnreadableException.class);
    }

    @Test
    void anotherKeyCanNotRead() {
        byte[] stored = cipher.encrypt(Secrets.generate(), ENDPOINT_A);
        SecretCipher other = new SecretCipher(key('B'), "k1");
        assertThatThrownBy(() -> other.decrypt(stored, "k1", ENDPOINT_A))
                .isInstanceOf(SecretUnreadableException.class);
        assertThatThrownBy(() -> cipher.decrypt(stored, "k2", ENDPOINT_A))
                .isInstanceOf(SecretUnreadableException.class)
                .hasMessageContaining("k2");
    }

    @Test
    void aMissingOrShortKeyFailsAtStartup() {
        assertThatThrownBy(() -> new SecretCipher("", "k1"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new SecretCipher(null, "k1"))
                .isInstanceOf(IllegalArgumentException.class);
        String sixteen = Base64.getEncoder().encodeToString(new byte[16]);
        assertThatThrownBy(() -> new SecretCipher(sixteen, "k1"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("32 bytes");
    }

    @Test
    void secretsHaveThePrefixAnd256Bits() {
        String secret = Secrets.generate();
        assertThat(secret).startsWith("whsec_").hasSize(6 + 43);
        assertThat(Base64.getUrlDecoder().decode(secret.substring(6))).hasSize(32);
        assertThat(Secrets.generate()).isNotEqualTo(secret);
    }

    /** A test key: 32 copies of one letter. */
    static String key(char c) {
        return Base64.getEncoder()
                .encodeToString(String.valueOf(c).repeat(32).getBytes(StandardCharsets.US_ASCII));
    }
}
