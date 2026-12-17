package com.paystream.notification.delivery;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayOutputStream;
import java.lang.reflect.Method;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The README's verification sample (phase-10 exit criterion) is real code: the sample receiver is
 * compiled here, its {@code verify} checked against our {@link Signer} and the published vectors,
 * and the README must show exactly the code between its {@code README:begin/end} markers.
 */
class SampleReceiverTest {

    static final Path SAMPLE =
            Path.of("../../samples/webhook-receiver/WebhookReceiver.java").toAbsolutePath();
    static final Path README = Path.of("../../README.md").toAbsolutePath();
    static final long T = SignerTest.T;
    static final byte[] BODY = SignerTest.BODY;

    static Method verify;

    @BeforeAll
    static void compile(@TempDir Path out) throws Exception {
        JavaCompiler javac = ToolProvider.getSystemJavaCompiler();
        ByteArrayOutputStream errors = new ByteArrayOutputStream();
        int rc = javac.run(null, null, errors, "-d", out.toString(), SAMPLE.toString());
        assertThat(rc).as(errors.toString(StandardCharsets.UTF_8)).isZero();
        URLClassLoader loader = new URLClassLoader(new URL[] {out.toUri().toURL()});
        verify =
                loader.loadClass("WebhookReceiver")
                        .getMethod("verify", String.class, byte[].class, List.class, long.class);
    }

    static boolean verify(String header, byte[] body, List<String> secrets, long now)
            throws Exception {
        return (boolean) verify.invoke(null, header, body, secrets, now);
    }

    @Test
    void acceptsWhatPaystreamSigns() throws Exception {
        String header = Signer.header(T, BODY, List.of(SignerTest.SECRET));
        assertThat(verify(header, BODY, List.of(SignerTest.SECRET), T)).isTrue();
        // the published vector, written out (README)
        assertThat(
                        verify(
                                "t=1734084931,v1=607cc8a1611348c23e2b662c25849aa373838b09bfae04811af478493e59f2e4",
                                BODY,
                                List.of(SignerTest.SECRET),
                                T))
                .isTrue();
    }

    @Test
    void refusesAnotherSecretAChangedBodyOrAReformattedBody() throws Exception {
        String header = Signer.header(T, BODY, List.of(SignerTest.SECRET));
        assertThat(verify(header, BODY, List.of("whsec_someone_else"), T)).isFalse();
        byte[] changed = BODY.clone();
        changed[10] ^= 1;
        assertThat(verify(header, changed, List.of(SignerTest.SECRET), T)).isFalse();
        byte[] reformatted =
                new String(BODY, StandardCharsets.UTF_8)
                        .replace(",", ", ")
                        .getBytes(StandardCharsets.UTF_8);
        assertThat(verify(header, reformatted, List.of(SignerTest.SECRET), T)).isFalse();
    }

    @Test
    void refusesOldAndFutureTimestampsButNotAtTheEdge() throws Exception {
        String header = Signer.header(T, BODY, List.of(SignerTest.SECRET));
        List<String> s = List.of(SignerTest.SECRET);
        assertThat(verify(header, BODY, s, T + 300)).isTrue();
        assertThat(verify(header, BODY, s, T + 301)).isFalse();
        assertThat(verify(header, BODY, s, T - 300)).isTrue();
        assertThat(verify(header, BODY, s, T - 301)).isFalse();
        // a replay with a fresh t but the old signature
        String replay = header.replace("t=" + T, "t=" + (T + 1000));
        assertThat(verify(replay, BODY, s, T + 1000)).isFalse();
    }

    @Test
    void duringARotationEitherSecretVerifies() throws Exception {
        String both = Signer.header(T, BODY, List.of(SignerTest.SECRET, SignerTest.PREVIOUS));
        assertThat(verify(both, BODY, List.of(SignerTest.PREVIOUS), T))
                .as("not deployed yet")
                .isTrue();
        assertThat(verify(both, BODY, List.of(SignerTest.SECRET), T)).as("deployed").isTrue();
        String newOnly = Signer.header(T, BODY, List.of(SignerTest.SECRET));
        assertThat(verify(newOnly, BODY, List.of(SignerTest.PREVIOUS), T))
                .as("after the overlap the old secret no longer verifies")
                .isFalse();
    }

    @Test
    void refusesMalformedHeaders() throws Exception {
        List<String> s = List.of(SignerTest.SECRET);
        for (String bad :
                new String[] {
                    null,
                    "",
                    "v1=607cc8",
                    "t=abc,v1=607cc8",
                    "t=1734084931",
                    "t=1734084931,v1",
                    "t=-5,v1=607cc8"
                }) {
            assertThat(verify(bad, BODY, s, T)).as(String.valueOf(bad)).isFalse();
        }
    }

    @Test
    void theReadmeShowsExactlyTheTestedCode() throws Exception {
        String sample = Files.readString(SAMPLE);
        String block =
                sample.substring(
                                sample.indexOf("// README:begin") + "// README:begin".length(),
                                sample.indexOf("    // README:end"))
                        .strip();
        String readme = Files.readString(README);
        assertThat(readme).contains(block.lines().map(String::strip).toList().getFirst());
        String normalizedReadme =
                readme.lines().map(String::strip).reduce("", (a, b) -> a + "\n" + b);
        String normalizedBlock =
                block.lines().map(String::strip).reduce("", (a, b) -> a + "\n" + b);
        assertThat(normalizedReadme).contains(normalizedBlock);
        assertThat(readme)
                .contains("607cc8a1611348c23e2b662c25849aa373838b09bfae04811af478493e59f2e4")
                .contains(SignerTest.SECRET)
                .contains(new String(BODY, StandardCharsets.UTF_8));
    }
}
