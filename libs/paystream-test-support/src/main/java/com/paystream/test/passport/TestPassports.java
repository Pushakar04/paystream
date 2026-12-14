package com.paystream.test.passport;

import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JOSEObjectType;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.ECDSASigner;
import com.nimbusds.jose.jwk.Curve;
import com.nimbusds.jose.jwk.ECKey;
import com.nimbusds.jose.jwk.KeyUse;
import com.nimbusds.jose.jwk.gen.ECKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.UUID;

/**
 * Mints gateway passports for service tests, standing in for the api-gateway. The service under
 * test trusts {@link #GATEWAY_KEY}'s public half (set {@code
 * paystream.security.passport.public-jwk} to {@link #publicJwkJson()}); {@link #ROGUE_KEY} is an
 * attacker's key with the same {@code kid}.
 */
public final class TestPassports {

    public static final ECKey GATEWAY_KEY = generate("test-gateway");
    public static final ECKey ROGUE_KEY = generate("test-gateway"); // same kid!

    private TestPassports() {}

    private static ECKey generate(String keyId) {
        try {
            return new ECKeyGenerator(Curve.P_256).keyID(keyId).keyUse(KeyUse.SIGNATURE).generate();
        } catch (JOSEException e) {
            throw new IllegalStateException(e);
        }
    }

    public static String publicJwkJson() {
        return GATEWAY_KEY.toPublicJWK().toJSONString();
    }

    public static String user(String merchantId, String userId, String role) {
        return builder().sub(userId).typ("USER").mer(merchantId).roles(role).sign();
    }

    public static String apiKey(String merchantId, String keyId, String mode) {
        return builder().sub(keyId).typ("API_KEY").mer(merchantId).mode(mode).sign();
    }

    public static String anonymous(String clientIp) {
        return builder().sub("anonymous").typ("ANONYMOUS").cip(clientIp).sign();
    }

    public static String service() {
        return builder().sub("svc_gateway").typ("SERVICE").sign();
    }

    public static Builder builder() {
        return new Builder();
    }

    /** Defaults produce a valid passport; each method breaks or changes one thing. */
    public static final class Builder {
        private final JWTClaimsSet.Builder claims =
                new JWTClaimsSet.Builder()
                        .issuer("paystream-gateway")
                        .audience("paystream-services")
                        .jwtID(UUID.randomUUID().toString());
        private Instant issuedAt = Instant.now();
        private Duration ttl = Duration.ofSeconds(60);
        private ECKey key = GATEWAY_KEY;
        private JWSAlgorithm alg = JWSAlgorithm.ES256;

        public Builder sub(String v) {
            claims.subject(v);
            return this;
        }

        public Builder typ(String v) {
            claims.claim("typ", v);
            return this;
        }

        public Builder mer(String v) {
            claims.claim("mer", v);
            return this;
        }

        public Builder roles(String... v) {
            claims.claim("roles", List.of(v));
            return this;
        }

        public Builder mode(String v) {
            claims.claim("mode", v);
            return this;
        }

        public Builder cip(String v) {
            claims.claim("cip", v);
            return this;
        }

        public Builder issuer(String v) {
            claims.issuer(v);
            return this;
        }

        public Builder audience(String v) {
            claims.audience(v);
            return this;
        }

        public Builder issuedAt(Instant v) {
            issuedAt = v;
            return this;
        }

        public Builder ttl(Duration v) {
            ttl = v;
            return this;
        }

        public Builder signedWith(ECKey v) {
            key = v;
            return this;
        }

        public String sign() {
            claims.issueTime(Date.from(issuedAt)).expirationTime(Date.from(issuedAt.plus(ttl)));
            try {
                SignedJWT jwt =
                        new SignedJWT(
                                new JWSHeader.Builder(alg)
                                        .keyID(key.getKeyID())
                                        .type(JOSEObjectType.JWT)
                                        .build(),
                                claims.build());
                jwt.sign(new ECDSASigner(key));
                return jwt.serialize();
            } catch (JOSEException e) {
                throw new IllegalStateException(e);
            }
        }
    }
}
