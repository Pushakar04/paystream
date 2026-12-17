package com.paystream.notification.delivery;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Fixed test vectors (design §8), computed with Python's {@code hmac} module, not with this code: a
 * merchant implementing verification in any language can check against the same numbers (published
 * in the README with 10c).
 */
class SignerTest {

    static final byte[] BODY =
            "{\"id\":\"evt_01JG7A00000000000000000016\",\"object\":\"event\",\"type\":\"payment.captured\"}"
                    .getBytes(StandardCharsets.UTF_8);
    static final long T = 1734084931L;
    static final String SECRET = "whsec_test_secret_for_the_readme_000000000000";
    static final String PREVIOUS = "whsec_previous_secret_00000000000000000000000";

    @Test
    void knownVector() {
        assertThat(Signer.v1(T, BODY, SECRET))
                .isEqualTo("607cc8a1611348c23e2b662c25849aa373838b09bfae04811af478493e59f2e4");
        assertThat(Signer.v1(0, "".getBytes(StandardCharsets.UTF_8), "whsec_x"))
                .isEqualTo("4e8c2621ad6b7e8ee9325e803d12429025d82e5abc79b476cf0efabfaf9a6e57");
    }

    @Test
    void duringARotationBothSecretsSignNewestFirst() {
        assertThat(Signer.header(T, BODY, List.of(SECRET, PREVIOUS)))
                .isEqualTo(
                        "t=1734084931"
                            + ",v1=607cc8a1611348c23e2b662c25849aa373838b09bfae04811af478493e59f2e4"
                            + ",v1=132943d450a57cd0f7a4d5b5e560805432cadeb1c448bbfde9eb0ac7ba41a317");
    }

    @Test
    void theTimestampAndEveryByteAreSigned() {
        String v1 = Signer.v1(T, BODY, SECRET);
        assertThat(Signer.v1(T + 1, BODY, SECRET)).isNotEqualTo(v1); // replay with a new t fails
        byte[] reformatted =
                new String(BODY, StandardCharsets.UTF_8)
                        .replace(",", ", ")
                        .getBytes(StandardCharsets.UTF_8);
        assertThat(Signer.v1(T, reformatted, SECRET)).isNotEqualTo(v1); // verify the RAW bytes
    }
}
