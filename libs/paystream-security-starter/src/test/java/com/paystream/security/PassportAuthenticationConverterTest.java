package com.paystream.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.paystream.common.apikey.ApiKeyMode;
import com.paystream.common.id.IdPrefix;
import com.paystream.common.id.PublicIds;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.InvalidBearerTokenException;

class PassportAuthenticationConverterTest {

    private static final String MER = PublicIds.newId(IdPrefix.MERCHANT);
    private static final String USR = PublicIds.newId(IdPrefix.MERCHANT_USER);
    private static final String KEY = PublicIds.newId(IdPrefix.API_KEY);

    @Test
    void userPassport() {
        Caller c =
                PassportAuthenticationConverter.toCaller(
                        jwt(USR, Map.of("typ", "USER", "mer", MER, "roles", List.of("DEVELOPER"))));
        assertThat(c.type()).isEqualTo(Caller.Type.USER);
        assertThat(c.role()).isEqualTo("DEVELOPER");
        assertThat(c.merchantId()).isEqualTo(PublicIds.decode(IdPrefix.MERCHANT, MER));
        assertThat(c.subjectId()).isEqualTo(PublicIds.decode(IdPrefix.MERCHANT_USER, USR));
    }

    @Test
    void apiKeyPassport() {
        Caller c =
                PassportAuthenticationConverter.toCaller(
                        jwt(KEY, Map.of("typ", "API_KEY", "mer", MER, "mode", "live")));
        assertThat(c.type()).isEqualTo(Caller.Type.API_KEY);
        assertThat(c.mode()).isEqualTo(ApiKeyMode.LIVE);
        assertThat(c.role()).isNull();
    }

    @Test
    void anonymousPassportCarriesOnlyTheClientIp() {
        Caller c =
                PassportAuthenticationConverter.toCaller(
                        jwt("anonymous", Map.of("typ", "ANONYMOUS", "cip", "203.0.113.7")));
        assertThat(c.type()).isEqualTo(Caller.Type.ANONYMOUS);
        assertThat(c.clientIp()).isEqualTo("203.0.113.7");
        assertThat(c.merchantId()).isNull();
    }

    @Test
    void servicePassport() {
        Caller c =
                PassportAuthenticationConverter.toCaller(
                        jwt("svc_gateway", Map.of("typ", "SERVICE")));
        assertThat(c.type()).isEqualTo(Caller.Type.SERVICE);
        assertThat(c.merchantId()).isNull();
    }

    @Test
    void everyKnownRoleIsAccepted() {
        for (String role : PassportClaims.KNOWN_ROLES) {
            Caller c =
                    PassportAuthenticationConverter.toCaller(
                            jwt(USR, Map.of("typ", "USER", "mer", MER, "roles", List.of(role))));
            assertThat(c.role()).isEqualTo(role);
        }
    }

    @Test
    void rejectsMalformedClaims() {
        assertInvalid(jwt(USR, Map.of("typ", "ROOT", "mer", MER)));
        assertInvalid(jwt(USR, Map.of("typ", "USER", "mer", MER, "roles", List.of("GOD"))));
        assertInvalid(jwt(USR, Map.of("typ", "USER", "mer", MER, "roles", List.of("owner"))));
        assertInvalid(jwt(USR, Map.of("typ", "USER", "mer", MER)));
        assertInvalid(
                jwt(USR, Map.of("typ", "USER", "mer", MER, "roles", List.of("OWNER", "ADMIN"))));
        assertInvalid(jwt(USR, Map.of("typ", "USER", "roles", List.of("OWNER"))));
        assertInvalid(
                jwt(
                        KEY,
                        Map.of(
                                "typ",
                                "USER",
                                "mer",
                                MER,
                                "roles",
                                List.of("OWNER")))); // key_ as user
        assertInvalid(jwt(KEY, Map.of("typ", "API_KEY", "mer", MER, "mode", "prod")));
        assertInvalid(jwt("usr_x", Map.of("typ", "SERVICE")));
    }

    private static void assertInvalid(Jwt jwt) {
        assertThatThrownBy(() -> PassportAuthenticationConverter.toCaller(jwt))
                .isInstanceOf(InvalidBearerTokenException.class);
    }

    private static Jwt jwt(String sub, Map<String, Object> claims) {
        Jwt.Builder b =
                Jwt.withTokenValue("t")
                        .header("alg", "ES256")
                        .subject(sub)
                        .issuedAt(Instant.now())
                        .expiresAt(Instant.now().plusSeconds(60));
        claims.forEach(b::claim);
        return b.build();
    }
}
