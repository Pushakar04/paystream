package com.paystream.merchant.api;

import static org.assertj.core.api.Assertions.assertThat;

import com.paystream.merchant.support.AbstractIntegrationTest;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;

class RegistrationIT extends AbstractIntegrationTest {

    @Test
    void registersMerchantWithOwnerAndAuditEvent() {
        String email = uniqueEmail();
        Response r = post("/v1/merchants", null, registerBody(email.toUpperCase()));

        assertThat(r.status()).isEqualTo(201);
        assertThat(r.header("Location")).isEqualTo("/v1/merchants/me");
        assertThat(r.body().path("merchant").path("id").asString()).startsWith("mer_");
        assertThat(r.body().path("merchant").path("status").asString()).isEqualTo("ACTIVE");
        assertThat(r.body().path("merchant").path("live_mode_enabled").asBoolean()).isFalse();
        assertThat(r.body().path("owner").path("id").asString()).startsWith("usr_");
        assertThat(r.body().path("owner").path("email").asString()).isEqualTo(email); // normalized
        assertThat(r.body().path("owner").path("role").asString()).isEqualTo("OWNER");
        assertThat(r.raw().body()).doesNotContain("password");
        // Microsecond precision, matching DATETIME(6): what we return is what a later read returns.
        assertThat(r.body().path("merchant").path("created_at").asString())
                .matches(".*T\\d{2}:\\d{2}:\\d{2}(\\.\\d{1,6})?Z");

        String storedHash =
                jdbc.queryForObject(
                        "SELECT password_hash FROM merchant_users WHERE email = ?",
                        String.class,
                        email);
        assertThat(storedHash).startsWith("{argon2}$argon2id$");
        Integer audits =
                jdbc.queryForObject(
                        "SELECT COUNT(*) FROM audit_events a JOIN merchant_users u"
                                + " ON u.merchant_id = a.merchant_id WHERE u.email = ?"
                                + " AND a.action = 'MERCHANT_REGISTERED'",
                        Integer.class,
                        email);
        assertThat(audits).isEqualTo(1);
    }

    @Test
    void duplicateEmailInDifferentCaseIsRejected() {
        String email = uniqueEmail();
        assertThat(post("/v1/merchants", null, registerBody(email)).status()).isEqualTo(201);

        Response dup = post("/v1/merchants", null, registerBody(email.toUpperCase()));

        assertThat(dup.status()).isEqualTo(409);
        assertThat(dup.code()).isEqualTo("EMAIL_ALREADY_REGISTERED");
        // The whole transaction rolled back: no orphan merchant without an owner.
        assertThat(
                        jdbc.queryForObject(
                                "SELECT COUNT(*) FROM merchants m WHERE NOT EXISTS (SELECT 1 FROM"
                                        + " merchant_users u WHERE u.merchant_id = m.id)",
                                Integer.class))
                .isZero();
    }

    @Test
    void concurrentRegistrationsWithSameEmailCreateExactlyOneAccount() throws Exception {
        String email = uniqueEmail();
        int threads = 20;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            List<Callable<Integer>> tasks = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                tasks.add(() -> post("/v1/merchants", null, registerBody(email)).status());
            }
            List<Integer> statuses = new ArrayList<>();
            for (Future<Integer> f : pool.invokeAll(tasks)) {
                statuses.add(f.get());
            }
            assertThat(statuses).filteredOn(s -> s == 201).hasSize(1);
            assertThat(statuses).filteredOn(s -> s == 409).hasSize(threads - 1);
        } finally {
            pool.shutdown();
        }
    }

    @Test
    void validatesInput() {
        Map<String, Object> body = new HashMap<>(registerBody(uniqueEmail()));
        body.put("country", "XX");
        body.put("default_currency", "EUR");
        body.put("display_name", "A");
        Response r = post("/v1/merchants", null, body);

        assertThat(r.status()).isEqualTo(400);
        assertThat(r.code()).isEqualTo("VALIDATION_FAILED");
        assertThat(r.body().path("errors").findValuesAsString("field"))
                .contains("country", "default_currency", "display_name");
    }

    @Test
    void rejectsShortPassword() {
        Response r =
                post(
                        "/v1/merchants",
                        null,
                        Map.of(
                                "display_name", "Acme",
                                "country", "IN",
                                "default_currency", "INR",
                                "owner", Map.of("email", uniqueEmail(), "password", "short")));
        assertThat(r.status()).isEqualTo(400);
        assertThat(r.body().path("detail").asString()).contains("between 12 and 128");
    }
}
