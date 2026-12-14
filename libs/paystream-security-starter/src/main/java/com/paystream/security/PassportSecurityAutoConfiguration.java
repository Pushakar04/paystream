package com.paystream.security;

import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.jwk.ECKey;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.source.ImmutableJWKSet;
import com.nimbusds.jose.proc.JWSVerificationKeySelector;
import com.nimbusds.jose.proc.SecurityContext;
import com.nimbusds.jwt.proc.DefaultJWTProcessor;
import java.text.ParseException;
import java.util.List;
import java.util.Objects;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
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
 * Request authentication for every servlet service behind the gateway.
 *
 * <p>A service trusts exactly one credential: a short-lived passport JWT signed by the gateway. Raw
 * API keys and dashboard access tokens are never accepted; the gateway verifies those and exchanges
 * them for a passport. Stateless: no sessions, no cookies, so no CSRF surface.
 *
 * <p>Runs before Spring Boot's own security auto-configurations, so its {@link SecurityFilterChain}
 * and {@link JwtDecoder} are the ones in use (Boot's back off when these beans exist).
 */
@AutoConfiguration(
        beforeName = {
            "org.springframework.boot.security.autoconfigure.web.servlet.ServletWebSecurityAutoConfiguration",
            "org.springframework.boot.security.autoconfigure.UserDetailsServiceAutoConfiguration",
            "org.springframework.boot.security.autoconfigure.actuate.web.servlet.ManagementWebSecurityAutoConfiguration",
            "org.springframework.boot.security.oauth2.server.resource.autoconfigure.OAuth2ResourceServerAutoConfiguration",
            "org.springframework.boot.security.oauth2.server.resource.autoconfigure.web.OAuth2ResourceServerWebSecurityAutoConfiguration"
        })
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@EnableConfigurationProperties(PassportProperties.class)
public class PassportSecurityAutoConfiguration {

    static final String[] ALWAYS_PUBLIC_GETS = {
        "/actuator/health",
        "/actuator/health/**",
        "/actuator/info",
        "/actuator/prometheus" // scraped on the private network; never routed by the gateway
    };

    /** Authorities of callers that may use non-public endpoints. ANONYMOUS is not one of them. */
    static final String[] IDENTIFIED_CALLERS = {"CALLER_USER", "CALLER_API_KEY", "CALLER_SERVICE"};

    @Bean
    @ConditionalOnMissingBean(SecurityFilterChain.class)
    SecurityFilterChain passportSecurityFilterChain(
            HttpSecurity http,
            JwtDecoder passportDecoder,
            ObjectMapper objectMapper,
            ObjectProvider<PublicEndpoints> publicEndpoints) {
        PublicEndpoints open = publicEndpoints.getIfAvailable(PublicEndpoints::none);
        var entryPoint = SecurityProblemResponses.entryPoint(objectMapper);
        var accessDenied = SecurityProblemResponses.accessDeniedHandler(objectMapper);
        http.csrf(AbstractHttpConfigurer::disable)
                .httpBasic(AbstractHttpConfigurer::disable)
                .formLogin(AbstractHttpConfigurer::disable)
                .logout(AbstractHttpConfigurer::disable)
                .requestCache(AbstractHttpConfigurer::disable)
                .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(auth -> {
                    if (!open.posts().isEmpty()) {
                        auth.requestMatchers(HttpMethod.POST, open.posts().toArray(String[]::new))
                                .permitAll();
                    }
                    if (!open.gets().isEmpty()) {
                        auth.requestMatchers(HttpMethod.GET, open.gets().toArray(String[]::new))
                                .permitAll();
                    }
                    auth.requestMatchers(HttpMethod.GET, ALWAYS_PUBLIC_GETS)
                            .permitAll()
                            .requestMatchers("/error")
                            .permitAll()
                            .requestMatchers("/internal/**")
                            .hasAuthority("CALLER_SERVICE")
                            .anyRequest()
                            .hasAnyAuthority(IDENTIFIED_CALLERS);
                })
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
    @ConditionalOnMissingBean(JwtDecoder.class)
    JwtDecoder passportDecoder(PassportProperties p) {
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

    static OAuth2TokenValidator<Jwt> passportValidator(PassportProperties p) {
        return new DelegatingOAuth2TokenValidator<>(
                new JwtTimestampValidator(p.clockSkew()),
                new JwtClaimValidator<Object>("exp", Objects::nonNull),
                new JwtIssuerValidator(p.issuer()),
                new JwtClaimValidator<List<String>>(
                        "aud", aud -> aud != null && aud.contains(p.audience())));
    }

    private static JWKSet parsePublicJwk(PassportProperties p) {
        try {
            return new JWKSet(ECKey.parse(p.publicJwk()).toPublicJWK());
        } catch (ParseException e) {
            throw new IllegalStateException("paystream.security.passport.public-jwk is invalid", e);
        }
    }
}
