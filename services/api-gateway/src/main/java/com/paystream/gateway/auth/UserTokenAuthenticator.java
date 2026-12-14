package com.paystream.gateway.auth;

import com.paystream.gateway.config.GatewayProperties;
import java.util.List;
import java.util.Objects;
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator;
import org.springframework.security.oauth2.jose.jws.SignatureAlgorithm;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtClaimValidator;
import org.springframework.security.oauth2.jwt.JwtException;
import org.springframework.security.oauth2.jwt.JwtIssuerValidator;
import org.springframework.security.oauth2.jwt.JwtTimestampValidator;
import org.springframework.security.oauth2.jwt.NimbusReactiveJwtDecoder;
import org.springframework.security.oauth2.jwt.ReactiveJwtDecoder;
import reactor.core.publisher.Mono;

/**
 * Verifies dashboard access tokens issued by merchant-service: ES256 signature against
 * merchant-service's JWKS (fetched and cached by Nimbus, refetched when an unknown {@code kid}
 * appears), right issuer and audience, not expired.
 */
public class UserTokenAuthenticator {

    private final ReactiveJwtDecoder decoder;

    public UserTokenAuthenticator(GatewayProperties properties) {
        GatewayProperties.UserToken p = properties.userToken();
        NimbusReactiveJwtDecoder nimbus =
                NimbusReactiveJwtDecoder.withJwkSetUri(
                                properties.merchantServiceUrl() + "/.well-known/jwks.json")
                        .jwsAlgorithm(SignatureAlgorithm.ES256)
                        .build();
        nimbus.setJwtValidator(
                new DelegatingOAuth2TokenValidator<>(
                        new JwtTimestampValidator(p.clockSkew()),
                        new JwtClaimValidator<Object>("exp", Objects::nonNull),
                        new JwtIssuerValidator(p.issuer()),
                        new JwtClaimValidator<List<String>>(
                                "aud", aud -> aud != null && aud.contains(p.audience()))));
        this.decoder = nimbus;
    }

    UserTokenAuthenticator(ReactiveJwtDecoder decoder) {
        this.decoder = decoder;
    }

    /** Empty when the token is invalid. */
    public Mono<Identity> authenticate(String token, String clientIp) {
        return decoder.decode(token)
                .flatMap(jwt -> Mono.justOrEmpty(toIdentity(jwt, clientIp)))
                .onErrorResume(JwtException.class, e -> Mono.empty());
    }

    private static Identity toIdentity(Jwt jwt, String clientIp) {
        List<String> roles = jwt.getClaimAsStringList("roles");
        String merchant = jwt.getClaimAsString("mer");
        if (!"USER".equals(jwt.getClaimAsString("typ"))
                || jwt.getSubject() == null
                || !jwt.getSubject().startsWith("usr_")
                || merchant == null
                || roles == null
                || roles.size() != 1) {
            return null;
        }
        return new Identity(
                Identity.Type.USER, jwt.getSubject(), merchant, List.copyOf(roles), null, clientIp);
    }
}
