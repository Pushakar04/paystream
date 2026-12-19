package com.paystream.common.log;

import static org.assertj.core.api.Assertions.assertThat;

import com.paystream.common.apikey.ApiKeyFormat;
import com.paystream.common.apikey.ApiKeyMode;
import com.paystream.common.id.IdPrefix;
import com.paystream.common.id.PublicIds;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * F13-f: every rule masks its secret and keeps what helps debugging; public ids, request ids and
 * amounts survive. All values here are TEST-ONLY and built at runtime where a scanner would flag a
 * literal.
 */
class SecretRedactorTest {

    private static final String B64_43 = "TEST-ONLY_x9Kq2mZr7vYp4LbN8wTc3HsJd6Fg1Ae_5";

    @Test
    void apiKeyKeepsItsPublicPrefix() {
        String key = ApiKeyFormat.generate(ApiKeyMode.TEST).plaintext();
        String prefix = key.substring(0, "ps_test_".length() + 13);

        String out = SecretRedactor.redact("rejected key " + key + " for mer_1");

        assertThat(out).isEqualTo("rejected key " + prefix + "[redacted] for mer_1");
        assertThat(out).doesNotContain(key.substring(prefix.length()));
    }

    @Test
    void aTruncatedApiKeyIsStillMasked() {
        String key = ApiKeyFormat.generate(ApiKeyMode.LIVE).plaintext();
        String cut = key.substring(0, key.length() - 20);

        assertThat(SecretRedactor.redact(cut))
                .endsWith("_[redacted]")
                .doesNotContain(cut.substring(21));
    }

    @ParameterizedTest
    @CsvSource(
            delimiter = '|',
            value = {
                "operator pso_alice_" + B64_43 + " ok | operator pso_alice_[redacted] ok",
                "refresh rt_" + B64_43 + " reused | refresh rt_[redacted] reused",
                "secret whsec_" + B64_43 + " | secret whsec_[redacted]",
                "Authorization: Bearer abc.DEF-123_xyz~ | Authorization: Bearer [redacted]",
                "authorization: bearer pso_bob_"
                        + B64_43
                        + " | authorization: bearer pso_bob_[redacted]",
                "Authorization: Basic dXNlcjpwYXNzd29yZA== | Authorization: Basic [redacted]",
                "{\"email\":\"jane.doe+test@example.com\"} |"
                        + " {\"email\":\"j[redacted]@example.com\"}",
                "login failed for a@b.co | login failed for a[redacted]@b.co",
                "password=hunter2-TEST-ONLY&next=1 | password=[redacted]&next=1",
                "{\"password\":\"Correct-Horse-TEST-ONLY\"} | {\"password\":\"[redacted]\"}",
                "X-Api-Key: local-acquirer-key-change-me | X-Api-Key: [redacted]",
                "client_secret = s3cr3t | client_secret = [redacted]",
                "card 4111111111111111 declined | card [redacted]1111 declined",
                "card 4111 1111 1111 1111 declined | card [redacted]1111 declined",
                "amex 378282246310005 | amex [redacted]0005",
            })
    void eachRuleMasksItsSecret(String in, String expected) {
        assertThat(SecretRedactor.redact(in)).isEqualTo(expected);
    }

    @Test
    void aJwtIsMasked() {
        Base64.Encoder b64 = Base64.getUrlEncoder().withoutPadding();
        String jwt =
                b64.encodeToString("{\"alg\":\"ES256\"}".getBytes(StandardCharsets.UTF_8))
                        + "."
                        + b64.encodeToString(
                                "{\"sub\":\"usr_TEST-ONLY\"}".getBytes(StandardCharsets.UTF_8))
                        + ".c2lnbmF0dXJlLVRFU1QtT05MWQ";

        assertThat(SecretRedactor.redact("passport " + jwt + " expired"))
                .isEqualTo("passport eyJ[redacted] expired");
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                // Public ids, request ids, amounts and ordinary log text.
                "payment pay_01JD8ZQ3K4M5N6P7Q8R9S0T1V2 captured for"
                        + " mer_01JD8ZQ3K4M5N6P7Q8R9S0T1V3",
                "request req_01MA7NQMK1EJEAHZAWRBE6B60V took 12 ms",
                "amount 125000 INR, refunded 2500",
                "event age 1734567890123 ms since epoch",
                "occurred_at_ms 1734567890127 (Luhn-valid, but a timestamp)",
                "offset 4111 partition 3",
                "uuid 0193b6f2-7c4d-7a1b-9e3f-41234567890a",
                "basic validation failed: amount must be positive",
                "the bearer of this message",
                "Request rejected with AUTHENTICATION_FAILED: Invalid API key.",
                "com.paystream.merchant.Foo@6d06d69c",
                "2026-12-19T23:00:18.402+05:30 started in 3.75 s",
                "operator action: alice projections.rebuild ok (200)",
                "card 4111111111111112 is not a valid number",
                "\tssl.key.password = null\n"
                        + "\tsasl.oauthbearer.client.credentials.client.secret = null",
                "ssl.truststore.password = [hidden]",
            })
    void publicIdsAndOrdinaryTextSurvive(String text) {
        assertThat(SecretRedactor.redact(text)).isEqualTo(text);
    }

    @Test
    void realPublicIdsSurvive() {
        for (IdPrefix prefix : IdPrefix.values()) {
            String id = PublicIds.newId(prefix);
            assertThat(SecretRedactor.redact(id)).as(prefix.name()).isEqualTo(id);
        }
    }

    @Test
    void nullAndEmptyComeBackAsTheyAre() {
        assertThat(SecretRedactor.redact(null)).isNull();
        assertThat(SecretRedactor.redact("")).isEmpty();
    }

    @Test
    void luhn() {
        assertThat(SecretRedactor.luhn("4111111111111111")).isTrue();
        assertThat(SecretRedactor.luhn("79927398713")).isTrue();
        assertThat(SecretRedactor.luhn("4111111111111112")).isFalse();
    }
}
