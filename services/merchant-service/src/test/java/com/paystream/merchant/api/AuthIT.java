package com.paystream.merchant.api;

import static org.assertj.core.api.Assertions.assertThat;

import com.nimbusds.jose.crypto.ECDSAVerifier;
import com.nimbusds.jose.jwk.ECKey;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jwt.SignedJWT;
import com.paystream.merchant.support.AbstractIntegrationTest;
import java.util.Map;
import org.junit.jupiter.api.Test;

class AuthIT extends AbstractIntegrationTest {

    @Test
    void loginIssuesVerifiableAccessTokenAndRefreshToken() throws Exception {
        Tenant t = registerTenant();

        Response r = login(t.ownerEmail().toUpperCase(), PASSWORD);

        assertThat(r.status()).isEqualTo(200);
        assertThat(r.header("Cache-Control")).contains("no-store");
        assertThat(r.body().path("token_type").asString()).isEqualTo("Bearer");
        assertThat(r.body().path("expires_in").asLong()).isEqualTo(900);
        assertThat(r.body().path("refresh_expires_in").asLong()).isEqualTo(604_800);
        assertThat(r.body().path("refresh_token").asString()).startsWith("rt_").hasSize(46);

        // The access token verifies with the published JWKS and carries the expected claims.
        SignedJWT jwt = SignedJWT.parse(r.body().path("access_token").asString());
        JWKSet jwks = JWKSet.parse(get("/.well-known/jwks.json", null).raw().body());
        ECKey publicKey = (ECKey) jwks.getKeyByKeyId(jwt.getHeader().getKeyID());
        assertThat(publicKey.isPrivate()).isFalse();
        assertThat(jwt.verify(new ECDSAVerifier(publicKey))).isTrue();
        assertThat(jwt.getHeader().getAlgorithm().getName()).isEqualTo("ES256");
        var claims = jwt.getJWTClaimsSet();
        assertThat(claims.getIssuer()).isEqualTo("paystream-merchant-service");
        assertThat(claims.getAudience()).containsExactly("paystream-dashboard");
        assertThat(claims.getSubject()).isEqualTo(t.ownerId());
        assertThat(claims.getStringClaim("mer")).isEqualTo(t.merchantId());
        assertThat(claims.getStringListClaim("roles")).containsExactly("OWNER");
        assertThat(claims.getStringClaim("typ")).isEqualTo("USER");
    }

    @Test
    void accessTokenIsNotAcceptedAsAPassport() {
        Tenant t = registerTenant();
        String accessToken = login(t.ownerEmail(), PASSWORD).body().path("access_token").asString();

        // Different key, issuer and audience: services only trust gateway passports.
        assertThat(get("/v1/merchants/me", accessToken).status()).isEqualTo(401);
    }

    @Test
    void wrongPasswordAndUnknownEmailAreIndistinguishable() {
        Tenant t = registerTenant();

        Response wrongPassword = login(t.ownerEmail(), "wrong password, long enough");
        Response unknownEmail = login(uniqueEmail(), PASSWORD);

        assertThat(wrongPassword.status()).isEqualTo(401).isEqualTo(unknownEmail.status());
        assertThat(wrongPassword.code()).isEqualTo("AUTHENTICATION_FAILED");
        assertThat(wrongPassword.body().path("detail"))
                .isEqualTo(unknownEmail.body().path("detail"));
    }

    @Test
    void fiveFailuresLockTheAccountUntilTheLockExpires() {
        Tenant t = registerTenant();
        for (int i = 0; i < 5; i++) {
            assertThat(login(t.ownerEmail(), "wrong password, long enough").status())
                    .isEqualTo(401);
        }

        // Correct password, but locked: same 401, nothing revealed.
        assertThat(login(t.ownerEmail(), PASSWORD).status()).isEqualTo(401);
        assertThat(
                        jdbc.queryForObject(
                                "SELECT COUNT(*) FROM audit_events a JOIN merchant_users u"
                                        + " ON u.id = a.actor_id WHERE u.email = ?"
                                        + " AND a.action = 'USER_LOCKED'",
                                Integer.class,
                                t.ownerEmail()))
                .isEqualTo(1);

        // Simulate the minute passing.
        jdbc.update(
                "UPDATE merchant_users SET locked_until = NOW(6) - INTERVAL 1 SECOND WHERE email ="
                        + " ?",
                t.ownerEmail());
        assertThat(login(t.ownerEmail(), PASSWORD).status()).isEqualTo(200);
        assertThat(
                        jdbc.queryForObject(
                                "SELECT failed_login_count FROM merchant_users WHERE email = ?",
                                Integer.class,
                                t.ownerEmail()))
                .isZero();
    }

    @Test
    void refreshRotatesAndReuseRevokesTheWholeFamily() {
        Tenant t = registerTenant();
        String first = login(t.ownerEmail(), PASSWORD).body().path("refresh_token").asString();

        Response rotated = refresh(first);
        assertThat(rotated.status()).isEqualTo(200);
        String second = rotated.body().path("refresh_token").asString();
        assertThat(second).isNotEqualTo(first);

        // An attacker replays the first token: rejected, and the family is burned...
        assertThat(refresh(first).status()).isEqualTo(401);
        // ...so the legitimate holder of the newest token must log in again too.
        assertThat(refresh(second).status()).isEqualTo(401);
        assertThat(
                        jdbc.queryForObject(
                                "SELECT COUNT(*) FROM audit_events a JOIN merchant_users u"
                                        + " ON u.id = a.actor_id WHERE u.email = ?"
                                        + " AND a.action = 'REFRESH_TOKEN_REUSED'",
                                Integer.class,
                                t.ownerEmail()))
                .isEqualTo(1);
    }

    @Test
    void expiredRefreshTokenIsRejected() {
        Tenant t = registerTenant();
        String token = login(t.ownerEmail(), PASSWORD).body().path("refresh_token").asString();
        jdbc.update(
                "UPDATE refresh_tokens r JOIN merchant_users u ON u.id = r.user_id"
                        + " SET r.expires_at = NOW(6) - INTERVAL 1 SECOND WHERE u.email = ?",
                t.ownerEmail());

        assertThat(refresh(token).status()).isEqualTo(401);
    }

    @Test
    void logoutRevokesTheSession() {
        Tenant t = registerTenant();
        String token = login(t.ownerEmail(), PASSWORD).body().path("refresh_token").asString();

        assertThat(post("/v1/auth/logout", null, Map.of("refresh_token", token)).status())
                .isEqualTo(204);
        assertThat(refresh(token).status()).isEqualTo(401);
        // Unknown tokens get the same 204: logout reveals nothing.
        assertThat(post("/v1/auth/logout", null, Map.of("refresh_token", "rt_nope")).status())
                .isEqualTo(204);
    }

    @Test
    void disabledUserCannotLogIn() {
        Tenant t = registerTenant();
        jdbc.update(
                "UPDATE merchant_users SET status = 'DISABLED' WHERE email = ?", t.ownerEmail());

        assertThat(login(t.ownerEmail(), PASSWORD).status()).isEqualTo(401);
    }

    private Response login(String email, String password) {
        return post("/v1/auth/login", null, Map.of("email", email, "password", password));
    }

    private Response refresh(String token) {
        return post("/v1/auth/refresh", null, Map.of("refresh_token", token));
    }
}
