package com.paystream.merchant.api;

import static org.assertj.core.api.Assertions.assertThat;

import com.paystream.merchant.support.AbstractIntegrationTest;
import com.paystream.merchant.support.TestPassports;
import java.time.Duration;
import java.time.Instant;
import org.junit.jupiter.api.Test;

/** Services accept only valid gateway passports (Phase 2 design §8, "Services (IT)"). */
class PassportSecurityIT extends AbstractIntegrationTest {

    @Test
    void validPassportIsAccepted() {
        Tenant t = registerTenant();
        Response r = get("/v1/merchants/me", t.ownerPassport());
        assertThat(r.status()).isEqualTo(200);
        assertThat(r.body().path("id").asString()).isEqualTo(t.merchantId());
    }

    @Test
    void missingPassportIs401ProblemJson() {
        Response r = get("/v1/merchants/me", null);
        assertThat(r.status()).isEqualTo(401);
        assertThat(r.header("Content-Type")).startsWith("application/problem+json");
        assertThat(r.header("WWW-Authenticate")).startsWith("Bearer");
        assertThat(r.code()).isEqualTo("AUTHENTICATION_FAILED");
        assertThat(r.body().path("request_id").asString()).startsWith("req_");
    }

    @Test
    void invalidPassportsAreRejected() {
        Tenant t = registerTenant();
        String[] invalid = {
            base(t).issuedAt(Instant.now().minus(Duration.ofMinutes(5))).sign(), // expired
            base(t).issuer("someone-else").sign(),
            base(t).audience("paystream-dashboard").sign(),
            base(t).signedWith(TestPassports.ROGUE_KEY).sign(), // same kid, wrong key
            base(t).roles("SUPERUSER").sign(),
            "not.a.jwt",
        };
        for (String passport : invalid) {
            assertThat(get("/v1/merchants/me", passport).status()).as(passport).isEqualTo(401);
        }
    }

    @Test
    void anonymousPassportWorksOnPublicRoutesAndRecordsTheClientIp() {
        String email = uniqueEmail();
        Response r =
                post("/v1/merchants", TestPassports.anonymous("203.0.113.7"), registerBody(email));
        assertThat(r.status()).isEqualTo(201);
        assertThat(
                        jdbc.queryForObject(
                                "SELECT a.ip_address FROM audit_events a JOIN merchant_users u"
                                        + " ON u.merchant_id = a.merchant_id WHERE u.email = ?",
                                String.class,
                                email))
                .isEqualTo("203.0.113.7");
    }

    @Test
    void anonymousPassportGrantsNothingOnProtectedRoutes() {
        assertThat(get("/v1/merchants/me", TestPassports.anonymous("203.0.113.7")).status())
                .isEqualTo(403);
    }

    @Test
    void jwksIsPublicAndContainsNoPrivateKeyMaterial() {
        Response r = get("/.well-known/jwks.json", null);
        assertThat(r.status()).isEqualTo(200);
        assertThat(r.body().path("keys").get(0).path("kty").asString()).isEqualTo("EC");
        assertThat(r.body().path("keys").get(0).has("d")).isFalse();
    }

    private static TestPassports.Builder base(Tenant t) {
        return TestPassports.builder()
                .sub(t.ownerId())
                .typ("USER")
                .mer(t.merchantId())
                .roles("OWNER");
    }
}
