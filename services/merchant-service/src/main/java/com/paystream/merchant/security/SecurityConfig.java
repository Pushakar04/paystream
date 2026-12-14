package com.paystream.merchant.security;

import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.jwk.ECKey;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.source.ImmutableJWKSet;
import com.nimbusds.jose.proc.JWSVerificationKeySelector;
import com.nimbusds.jose.proc.SecurityContext;
import com.nimbusds.jwt.proc.DefaultJWTProcessor;
import java.text.ParseException;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2TokenValidator;
import org.springframework.security.oauth2.jose.jws.SignatureAlgorithm;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtClaimValidator;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtIssuerValidator;
import org.springframework.security.oauth2.jwt.JwtTimestampValidator;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.security.web.SecurityFilterChain;
import tools.jackson.databind.ObjectMapper;

/**
 * Request authentication for merchant-service.
 *
 * <p>The service trusts exactly one credential: a short-lived passport JWT signed by the gateway.
 * Raw API keys and dashboard access tokens are never accepted here; the gateway verifies those and
 * exchanges them for a passport. Stateless: no sessions, no cookies, so no CSRF surface.
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(SecurityProperties.class)
public class SecurityConfig {

    /** Endpoints that work without a passport. Everything else requires one. */
    static final String[] PUBLIC_POSTS = {
        "/v1/merchants", "/v1/auth/login", "/v1/auth/refresh", "/v1/auth/logout"
    };

    static final String[] PUBLIC_GETS = {
        "/.well-known/jwks.json",
        "/actuator/health",
        "/actuator/health/**",
        "/actuator/info",
        "/actuator/prometheus" // scraped on the private network; never routed by the gateway
    };

    @Bean
    SecurityFilterChain securityFilterChain(
            HttpSecurity http, JwtDecoder passportDecoder, ObjectMapper objectMapper) {
        var entryPoint = ProblemResponses.entryPoint(objectMapper);
        var accessDenied = ProblemResponses.accessDeniedHandler(objectMapper);
        http.csrf(AbstractHttpConfigurer::disable)
                .httpBasic(AbstractHttpConfigurer::disable)
                .formLogin(AbstractHttpConfigurer::disable)
                .logout(AbstractHttpConfigurer::disable)
                .requestCache(AbstractHttpConfigurer::disable)
                .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(auth ->
                        auth.requestMatchers(HttpMethod.POST, PUBLIC_POSTS)
                                .permitAll()
                                .requestMatchers(HttpMethod.GET, PUBLIC_GETS)
                                .permitAll()
                                .requestMatchers("/error")
                                .permitAll()
                                .requestMatchers("/internal/**")
                                .hasAuthority("CALLER_SERVICE")
                                .anyRequest()
                                .authenticated())
                .oauth2ResourceServer(oauth ->
                        oauth.jwt(jwt ->
                                        jwt.decoder(passportDecoder)
                                                .jwtAuthenticationConverter(
                                                        new PassportAuthenticationConverter()))
                                .authenticationEntryPoint(entryPoint)
                                .accessDeniedHandler(accessDenied))
                .exceptionHandling(e ->
                        e.authenticationEntryPoint(entryPoint).accessDeniedHandler(accessDenied));
        return http.build();
    }

    /** Verifies gateway passports: ES256 only, right issuer and audience, not expired. */
    @Bean
    JwtDecoder passportDecoder(SecurityProperties properties) {
        SecurityProperties.Passport p = properties.passport();
        boolean hasUri = p.jwkSetUri() != null && !p.jwkSetUri().isBlank();
        boolean hasKey = p.publicJwk() != null && !p.publicJwk().isBlank();
        if (hasUri == hasKey) {
            throw new IllegalStateException(
                    "Set exactly one of paystream.security.passport.jwk-set-uri or public-jwk");
        }
        NimbusJwtDecoder decoder;
        if (hasUri) {
            decoder =
                    NimbusJwtDecoder.withJwkSetUri(p.jwkSetUri())
                            .jwsAlgorithm(SignatureAlgorithm.ES256)
                            .build();
        } else {
            DefaultJWTProcessor<SecurityContext> processor = new DefaultJWTProcessor<>();
            processor.setJWSKeySelector(
                    new JWSVerificationKeySelector<>(
                            JWSAlgorithm.ES256, new ImmutableJWKSet<>(parsePublicJwk(p))));
            processor.setJWTClaimsSetVerifier((claims, context) -> {}); // validators below
            decoder = new NimbusJwtDecoder(processor);
        }
        decoder.setJwtValidator(passportValidator(p));
        return decoder;
    }

    static OAuth2TokenValidator<Jwt> passportValidator(SecurityProperties.Passport p) {
        return new DelegatingOAuth2TokenValidator<>(
                new JwtTimestampValidator(p.clockSkew()),
                new JwtClaimValidator<Object>("exp", Objects::nonNull),
                new JwtIssuerValidator(p.issuer()),
                new JwtClaimValidator<List<String>>(
                        "aud", aud -> aud != null && aud.contains(p.audience())));
    }

    private static JWKSet parsePublicJwk(SecurityProperties.Passport p) {
        try {
            return new JWKSet(ECKey.parse(p.publicJwk()).toPublicJWK());
        } catch (ParseException e) {
            throw new IllegalStateException("paystream.security.passport.public-jwk is invalid", e);
        }
    }

    /**
     * Ticks in microseconds because MySQL {@code DATETIME(6)} stores microseconds: with a
     * nanosecond clock, the {@code created_at} we return at creation would differ from the value
     * read back later.
     */
    @Bean
    Clock clock() {
        return Clock.tick(Clock.systemUTC(), Duration.ofNanos(1_000));
    }

    @Bean
    SigningKeys signingKeys(SecurityProperties properties) {
        return new SigningKeys(properties.accessToken());
    }

    @Bean
    AccessTokenIssuer accessTokenIssuer(
            SigningKeys keys, SecurityProperties properties, Clock clock) {
        return new AccessTokenIssuer(keys, properties.accessToken(), clock);
    }

    @Bean
    ApiKeyHasher apiKeyHasher(SecurityProperties properties) {
        return new ApiKeyHasher(
                properties.apiKey().peppers(), properties.apiKey().currentPepperVersion());
    }

    @Bean
    PasswordHasher passwordHasher(SecurityProperties properties) {
        return new PasswordHasher(
                properties.password().maxConcurrentHashes(),
                properties.password().acquireTimeout().toMillis());
    }
}
