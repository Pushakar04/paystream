package com.paystream.gateway.it;

import static org.assertj.core.api.Assertions.assertThat;

import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.paystream.common.id.IdPrefix;
import com.paystream.common.id.PublicIds;
import com.paystream.gateway.support.AbstractGatewayIT;
import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** User tokens, public routes, header hygiene, routing boundaries and rate limits. */
class EdgeGatewayIT extends AbstractGatewayIT {

    @Test
    void userTokenBecomesAUserPassport() throws Exception {
        String user = PublicIds.newId(IdPrefix.MERCHANT_USER);
        String merchant = PublicIds.newId(IdPrefix.MERCHANT);

        Response r =
                get("/v1/audit-events", userToken(user, merchant, "ADMIN", Duration.ofMinutes(15)));

        assertThat(r.status()).isEqualTo(200);
        JWTClaimsSet c =
                SignedJWT.parse(r.forwarded("Authorization").substring(7)).getJWTClaimsSet();
        assertThat(c.getStringClaim("typ")).isEqualTo("USER");
        assertThat(c.getSubject()).isEqualTo(user);
        assertThat(c.getStringClaim("mer")).isEqualTo(merchant);
        assertThat(c.getStringListClaim("roles")).containsExactly("ADMIN");
        assertThat(c.getIssuer()).isEqualTo("paystream-gateway"); // re-signed, not passed through
    }

    @Test
    void invalidUserTokensAreRejected() {
        String user = PublicIds.newId(IdPrefix.MERCHANT_USER);
        String merchant = PublicIds.newId(IdPrefix.MERCHANT);
        String expired = userToken(user, merchant, "OWNER", Duration.ofMinutes(-5));
        String wrongAudience =
                userToken(
                        new JWTClaimsSet.Builder()
                                .issuer("paystream-merchant-service")
                                .audience("paystream-services") // a passport's audience
                                .subject(user)
                                .claim("typ", "USER")
                                .claim("mer", merchant)
                                .claim("roles", List.of("OWNER"))
                                .expirationTime(Date.from(Instant.now().plusSeconds(600)))
                                .build());

        for (String token :
                new String[] {expired, wrongAudience, "eyJhbGciOiJub25lIn0.e30.", "garbage"}) {
            assertThat(get("/v1/merchants/me", token).status()).as(token).isEqualTo(401);
        }
        assertThat(get("/v1/merchants/me", null).status()).isEqualTo(401);
    }

    @Test
    void publicRoutesGetAnAnonymousPassportWithTheClientIp() throws Exception {
        Response r =
                send(
                        "POST",
                        "/v1/auth/login",
                        Map.of("Authorization", "Bearer something-the-client-made-up"));

        assertThat(r.status()).isEqualTo(200);
        JWTClaimsSet c =
                SignedJWT.parse(r.forwarded("Authorization").substring(7)).getJWTClaimsSet();
        assertThat(c.getStringClaim("typ")).isEqualTo("ANONYMOUS");
        assertThat(c.getStringClaim("cip")).isEqualTo("127.0.0.1");
    }

    @Test
    void spoofableHeadersAreStripped() {
        Response r =
                send(
                        "POST",
                        "/v1/auth/login",
                        Map.of(
                                "X-Paystream-Merchant-Id", "mer_victim",
                                "X-Forwarded-For", "6.6.6.6",
                                "X-Real-IP", "6.6.6.6",
                                "X-Request-Id", "bad id with spaces"));

        assertThat(r.forwarded("X-Paystream-Merchant-Id")).isNull();
        assertThat(r.forwarded("X-Real-IP")).isNull();
        assertThat(r.raw().body()).doesNotContain("6.6.6.6");
        assertThat(r.forwarded("X-Request-Id"))
                .startsWith("req_")
                .isEqualTo(r.header("X-Request-Id"));
    }

    @Test
    void wellFormedRequestIdIsPropagated() {
        Response r = send("POST", "/v1/auth/login", Map.of("X-Request-Id", "req_from_client_42"));
        assertThat(r.header("X-Request-Id")).isEqualTo("req_from_client_42");
        assertThat(r.forwarded("X-Request-Id")).isEqualTo("req_from_client_42");
    }

    @Test
    void internalAndUnknownPathsAreNotRouted() {
        String key = PublicIds.newId(IdPrefix.API_KEY);
        for (String path :
                new String[] {
                    "/internal/v1/api-keys/verify", "/actuator/health", "/v1/nope", "/"
                }) {
            Response r = send("POST", path, Map.of());
            assertThat(r.status()).as(path).isEqualTo(404);
            assertThat(r.code()).isEqualTo("RESOURCE_NOT_FOUND");
        }
        assertThat(STUB.verifyCalls.get()).isZero();
        assertThat(key).startsWith("key_");
    }

    @Test
    void loginIsRateLimitedPerIpWithProblemJson() {
        int allowed = 0;
        Response last = null;
        for (int i = 0; i < 12; i++) {
            last = send("POST", "/v1/auth/login", Map.of());
            if (last.status() == 200) {
                allowed++;
            }
        }
        assertThat(allowed).isEqualTo(10); // the burst capacity
        assertThat(last.status()).isEqualTo(429);
        assertThat(last.code()).isEqualTo("RATE_LIMITED");
        assertThat(last.header("Content-Type")).startsWith("application/problem+json");
        assertThat(Long.parseLong(last.header("Retry-After")))
                .isBetween(1L, 12L); // 5/min = 1 per 12 s
    }

    @Test
    void passportJwksIsPublicWithoutPrivateKeyMaterial() {
        Response r = get("/.well-known/passport-jwks.json", null);
        assertThat(r.status()).isEqualTo(200);
        assertThat(r.body().path("keys").get(0).path("crv").asString()).isEqualTo("P-256");
        assertThat(r.body().path("keys").get(0).has("d")).isFalse();
    }
}
