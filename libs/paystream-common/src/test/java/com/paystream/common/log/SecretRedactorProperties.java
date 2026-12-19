package com.paystream.common.log;

import static org.assertj.core.api.Assertions.assertThat;

import com.paystream.common.apikey.ApiKeyFormat;
import com.paystream.common.apikey.ApiKeyMode;
import java.util.Base64;
import net.jqwik.api.Arbitraries;
import net.jqwik.api.Arbitrary;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.Provide;
import net.jqwik.api.constraints.AlphaChars;
import net.jqwik.api.constraints.NumericChars;
import net.jqwik.api.constraints.StringLength;

/** F13-f properties: idempotent, and a secret is masked wherever it sits in the text. */
class SecretRedactorProperties {

    @Property
    void redactingTwiceIsRedactingOnce(@ForAll String text) {
        String once = SecretRedactor.redact(text);
        assertThat(SecretRedactor.redact(once)).isEqualTo(once);
    }

    @Property
    void redactingTwiceIsRedactingOnceForSecretLadenText(@ForAll("secretLaden") String text) {
        String once = SecretRedactor.redact(text);
        assertThat(SecretRedactor.redact(once)).isEqualTo(once);
    }

    @Property
    void aSecretIsMaskedWhereverItSits(
            @ForAll("secrets") String secret,
            @ForAll @AlphaChars @NumericChars @StringLength(max = 20) String before,
            @ForAll("separators") String left,
            @ForAll("separators") String right,
            @ForAll @AlphaChars @StringLength(max = 20) String after) {
        String text = before + left + secret + right + after;
        String out = SecretRedactor.redact(text);
        // The random part of the secret (its last 16 characters) never survives.
        assertThat(out).doesNotContain(secret.substring(secret.length() - 16));
    }

    @Provide
    Arbitrary<String> separators() {
        return Arbitraries.of(" ", "\"", "'", "(", ")", "[", "]", ",", "=", ": ", "\n", "\t");
    }

    @Provide
    Arbitrary<String> secrets() {
        Arbitrary<String> b64 =
                Arbitraries.randoms()
                        .map(r -> {
                            byte[] bytes = new byte[32];
                            r.nextBytes(bytes);
                            return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
                        });
        Arbitrary<String> name = Arbitraries.strings().withCharRange('a', 'z').ofLength(5);
        return Arbitraries.oneOf(
                Arbitraries.of(ApiKeyMode.values()).map(m -> ApiKeyFormat.generate(m).plaintext()),
                b64.map(s -> "rt_" + s),
                b64.map(s -> "whsec_" + s),
                net.jqwik.api.Combinators.combine(name, b64).as((n, s) -> "pso_" + n + "_" + s),
                b64.map(s -> "Bearer " + s),
                b64.map(s -> "eyJ" + s.substring(0, 20) + "." + s.substring(20) + ".sig"));
    }

    @Provide
    Arbitrary<String> secretLaden() {
        return Arbitraries.oneOf(secrets(), Arbitraries.strings().ofMaxLength(30))
                .list()
                .ofMaxSize(5)
                .map(parts -> String.join(" ", parts));
    }
}
