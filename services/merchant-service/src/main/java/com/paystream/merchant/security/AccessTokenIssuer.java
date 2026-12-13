package com.paystream.merchant.security;

import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.source.ImmutableJWKSet;
import com.paystream.merchant.domain.Merchant;
import com.paystream.merchant.domain.MerchantUser;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.security.oauth2.jose.jws.SignatureAlgorithm;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.security.oauth2.jwt.NimbusJwtEncoder;

/**
 * Issues 15-minute dashboard access tokens. The gateway verifies them (JWKS) and exchanges them for
 * an internal passport; services never accept these tokens directly (different issuer, audience and
 * key).
 */
public class AccessTokenIssuer {

    private final JwtEncoder encoder;
    private final String keyId;
    private final SecurityProperties.AccessToken props;
    private final Clock clock;

    public AccessTokenIssuer(SigningKeys keys, SecurityProperties.AccessToken props, Clock clock) {
        this.encoder = new NimbusJwtEncoder(new ImmutableJWKSet<>(new JWKSet(keys.signingKey())));
        this.keyId = keys.signingKey().getKeyID();
        this.props = props;
        this.clock = clock;
    }

    public String issue(MerchantUser user, Merchant merchant) {
        Instant now = clock.instant();
        JwtClaimsSet claims =
                JwtClaimsSet.builder()
                        .issuer(props.issuer())
                        .audience(List.of(props.audience()))
                        .subject(user.publicId())
                        .issuedAt(now)
                        .expiresAt(now.plus(props.ttl()))
                        .id(UUID.randomUUID().toString())
                        .claim("typ", "USER")
                        .claim("mer", merchant.publicId())
                        .claim("roles", List.of(user.getRole().name()))
                        .build();
        JwsHeader header = JwsHeader.with(SignatureAlgorithm.ES256).keyId(keyId).build();
        return encoder.encode(JwtEncoderParameters.from(header, claims)).getTokenValue();
    }

    public Duration ttl() {
        return props.ttl();
    }
}
