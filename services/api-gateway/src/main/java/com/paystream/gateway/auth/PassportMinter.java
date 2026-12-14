package com.paystream.gateway.auth;

import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.jwk.Curve;
import com.nimbusds.jose.jwk.ECKey;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.KeyUse;
import com.nimbusds.jose.jwk.gen.ECKeyGenerator;
import com.nimbusds.jose.jwk.source.ImmutableJWKSet;
import com.paystream.gateway.config.GatewayProperties;
import java.text.ParseException;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.oauth2.jose.jws.SignatureAlgorithm;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.security.oauth2.jwt.NimbusJwtEncoder;

/**
 * Signs passports: 60-second ES256 JWTs that replace the client's credential before a request
 * reaches a service (Phase 2 design §2.2). Services verify them with the public key published at
 * {@code /.well-known/passport-jwks.json}.
 */
public class PassportMinter {

    private static final Logger log = LoggerFactory.getLogger(PassportMinter.class);

    private final ECKey key;
    private final JwtEncoder encoder;
    private final GatewayProperties.Passport props;
    private final Clock clock;

    public PassportMinter(GatewayProperties.Passport props, Clock clock) {
        this.key = loadKey(props);
        this.encoder = new NimbusJwtEncoder(new ImmutableJWKSet<>(new JWKSet(key)));
        this.props = props;
        this.clock = clock;
    }

    public String mint(Identity identity, String requestId) {
        JwtClaimsSet.Builder claims =
                base().subject(identity.subject())
                        .claim("typ", identity.type().name())
                        .claim("rid", requestId)
                        .claim("cip", identity.clientIp());
        if (identity.merchantId() != null) {
            claims.claim("mer", identity.merchantId());
        }
        if (!identity.roles().isEmpty()) {
            claims.claim("roles", identity.roles());
        }
        if (identity.mode() != null) {
            claims.claim("mode", identity.mode());
        }
        return sign(claims.build());
    }

    /** For the gateway's own calls to internal endpoints (API key verification). */
    public String mintService() {
        return sign(base().subject("svc_gateway").claim("typ", "SERVICE").build());
    }

    public JWKSet publicJwkSet() {
        return new JWKSet(key.toPublicJWK());
    }

    private JwtClaimsSet.Builder base() {
        Instant now = clock.instant();
        return JwtClaimsSet.builder()
                .issuer(props.issuer())
                .audience(List.of(props.audience()))
                .issuedAt(now)
                .expiresAt(now.plus(props.ttl()))
                .id(UUID.randomUUID().toString());
    }

    private String sign(JwtClaimsSet claims) {
        JwsHeader header = JwsHeader.with(SignatureAlgorithm.ES256).keyId(key.getKeyID()).build();
        return encoder.encode(JwtEncoderParameters.from(header, claims)).getTokenValue();
    }

    private static ECKey loadKey(GatewayProperties.Passport props) {
        String jwk = props.signingJwk();
        if (jwk != null && !jwk.isBlank()) {
            try {
                ECKey key = ECKey.parse(jwk);
                if (!key.isPrivate()
                        || !Curve.P_256.equals(key.getCurve())
                        || key.getKeyID() == null) {
                    throw new IllegalStateException(
                            "Passport signing JWK must be a private P-256 key with a kid");
                }
                return key;
            } catch (ParseException e) {
                throw new IllegalStateException("Passport signing JWK is invalid", e);
            }
        }
        if (!props.allowEphemeralKey()) {
            throw new IllegalStateException(
                    "paystream.gateway.passport.signing-jwk is required"
                            + " (ephemeral keys only in local/test profiles)");
        }
        log.warn("Using an EPHEMERAL passport signing key (dev only)");
        try {
            // Random kid: services that cached the previous key see an unknown kid and refetch.
            return new ECKeyGenerator(Curve.P_256)
                    .keyID("ephemeral-" + UUID.randomUUID().toString().substring(0, 8))
                    .keyUse(KeyUse.SIGNATURE)
                    .generate();
        } catch (JOSEException e) {
            throw new IllegalStateException(e);
        }
    }
}
