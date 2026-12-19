package com.paystream.merchant.security;

import static org.assertj.core.api.Assertions.assertThat;

import com.paystream.merchant.support.AbstractIntegrationTest;
import com.paystream.test.passport.TestPassports;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

/**
 * F13-e, the canary (phase-13 §2.4): run every flow that handles a secret, collect each secret the
 * service hands out or receives, and assert that none of them reaches the logs. Not even masked: a
 * mask in the output means some code logged a secret and the safety net caught it, and that is a
 * bug to fix, not a pass.
 */
@ExtendWith(OutputCaptureExtension.class)
class LogCanaryIT extends AbstractIntegrationTest {

    private static final Logger LOG = LoggerFactory.getLogger(LogCanaryIT.class);

    @Test
    void noSecretFromAnyFlowReachesTheLogs(CapturedOutput output) {
        List<String> secrets = new ArrayList<>();
        Tenant t = registerTenant();
        secrets.add(PASSWORD);
        secrets.add(t.ownerEmail());

        // Login (right and wrong password), refresh, reuse (family revoked), logout.
        Response login = login(t.ownerEmail(), PASSWORD);
        assertThat(login.status()).isEqualTo(200);
        String access = login.body().path("access_token").asString();
        String refresh1 = login.body().path("refresh_token").asString();
        secrets.add(access);
        secrets.add(refresh1);
        String wrong = "wrong-password-TEST-ONLY-" + System.nanoTime();
        secrets.add(wrong);
        assertThat(login(t.ownerEmail(), wrong).status()).isEqualTo(401);

        Response refreshed = post("/v1/auth/refresh", null, Map.of("refresh_token", refresh1));
        assertThat(refreshed.status()).isEqualTo(200);
        String refresh2 = refreshed.body().path("refresh_token").asString();
        secrets.add(refresh2);
        secrets.add(refreshed.body().path("access_token").asString());
        assertThat(post("/v1/auth/refresh", null, Map.of("refresh_token", refresh1)).status())
                .isEqualTo(401);
        String refresh3 = login(t.ownerEmail(), PASSWORD).body().path("refresh_token").asString();
        secrets.add(refresh3);
        assertThat(post("/v1/auth/logout", null, Map.of("refresh_token", refresh3)).status())
                .isEqualTo(204);

        // API key: create, verify, rotate, verify the new one, a tampered one, revoke.
        Response created =
                post("/v1/api-keys", t.ownerPassport(), Map.of("name", "canary", "mode", "test"));
        assertThat(created.status()).isEqualTo(201);
        String key1 = created.body().path("secret").asString();
        secrets.add(key1);
        assertThat(verify(key1).status()).isEqualTo(200);
        Response rotated =
                post(
                        "/v1/api-keys/" + created.body().path("id").asString() + "/rotate",
                        t.ownerPassport(),
                        Map.of("expire_previous_in_hours", 1));
        assertThat(rotated.status()).isEqualTo(201);
        String key2 = rotated.body().path("secret").asString();
        secrets.add(key2);
        assertThat(verify(key2).status()).isEqualTo(200);
        String tampered = key2.substring(0, key2.length() - 8) + "AAAAAAAA";
        secrets.add(tampered);
        assertThat(verify(tampered).status()).isEqualTo(401);
        assertThat(
                        delete(
                                        "/v1/api-keys/" + rotated.body().path("id").asString(),
                                        t.ownerPassport())
                                .status())
                .isEqualTo(204);

        // A request body the service can't read, with a secret inside it.
        Response bad =
                post("/v1/auth/refresh", null, Map.of("refresh_token", Map.of("value", key2)));
        assertThat(bad.status()).isEqualTo(400);

        String logs = output.getAll();
        assertThat(logs).as("the flows ran and logged something").isNotBlank();
        for (String secret : secrets) {
            assertThat(logs).as("a secret reached the logs").doesNotContain(secret);
        }
        // The *random* parts too (an email's local part, a key's secret part), whatever the shape.
        assertThat(logs).doesNotContain(t.ownerEmail().substring(0, t.ownerEmail().indexOf('@')));
        assertThat(logs)
                .doesNotContain(key1.substring(21, 50))
                .doesNotContain(key2.substring(21, 50));
        assertThat(logs)
                .as("no masking happened: nothing tried to log a secret")
                .doesNotContain(SECRET_MASK);
        assertEveryLineIsJson(logs);
    }

    @Test
    void aSecretLoggedByMistakeIsMaskedInTheJsonLog(CapturedOutput output) {
        Tenant t = registerTenant();
        String refresh = login(t.ownerEmail(), PASSWORD).body().path("refresh_token").asString();

        // The bug the net exists for: a toString() or an exception message carrying a secret.
        LOG.warn(
                "refresh failed for {} ({})",
                Map.of("refresh_token", refresh),
                t.ownerEmail(),
                new IllegalStateException("token " + refresh + " rejected"));

        String line =
                output.getAll()
                        .lines()
                        .filter(l -> l.contains("refresh failed for"))
                        .findFirst()
                        .orElseThrow();
        assertEveryLineIsJson(output.getAll());
        assertThat(JSON.readTree(line).path("message").asString())
                .isEqualTo(
                        "refresh failed for {refresh_token=rt_[redacted]}"
                                + " (u[redacted]@example.com)");
        assertThat(line)
                .startsWith("{")
                .doesNotContain(refresh)
                .doesNotContain(t.ownerEmail())
                .contains("rt_[redacted]")
                .contains("u[redacted]@example.com")
                .contains("token rt_[redacted] rejected"); // the stack trace too
    }

    /** Redaction must never break the JSON a log pipeline parses. */
    private static void assertEveryLineIsJson(String logs) {
        logs.lines()
                .filter(l -> l.startsWith("{"))
                .forEach(l ->
                        assertThat(JSON.readTree(l).path("@timestamp").isMissingNode())
                                .as("not valid JSON: %s", l)
                                .isFalse());
    }

    private static final String SECRET_MASK = com.paystream.common.log.SecretRedactor.MASK;

    private Response login(String email, String password) {
        return post("/v1/auth/login", null, Map.of("email", email, "password", password));
    }

    private Response verify(String key) {
        return post(
                "/internal/v1/api-keys/verify", TestPassports.service(), Map.of("api_key", key));
    }
}
