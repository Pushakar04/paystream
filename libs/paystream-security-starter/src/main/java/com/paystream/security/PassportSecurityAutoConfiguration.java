package com.paystream.security;

import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.jwk.ECKey;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.source.ImmutableJWKSet;
import com.nimbusds.jose.proc.JWSVerificationKeySelector;
import com.nimbusds.jose.proc.SecurityContext;
import com.nimbusds.jwt.proc.DefaultJWTProcessor;
import com.paystream.security.ops.OperatorAudit;
import com.paystream.security.ops.OperatorProperties;
import com.paystream.security.ops.OperatorTokenFilter;
import com.paystream.security.ops.OperatorTokens;
import io.micrometer.core.instrument.MeterRegistry;
import java.text.ParseException;
import java.util.List;
import java.util.Objects;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.security.autoconfigure.actuate.web.servlet.EndpointRequest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.core.env.Environment;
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
import org.springframework.security.web.access.intercept.AuthorizationFilter;
import org.springframework.security.web.context.SecurityContextHolderFilter;
import org.springframework.security.web.util.matcher.AndRequestMatcher;
import org.springframework.security.web.util.matcher.RequestMatcher;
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

    /** Authorities of callers that may use non-public endpoints. ANONYMOUS is not one of them. */
    static final String[] IDENTIFIED_CALLERS = {"CALLER_USER", "CALLER_API_KEY", "CALLER_SERVICE"};

    /**
     * Management endpoints (either port): health, info and prometheus open for GET, every other
     * endpoint for operators only (phase-13 §2.2, P13-2). Runs before the passport chain, which
     * never sees an actuator request: a passport, even a merchant OWNER's, is not an operator.
     */
    @Configuration(proxyBeanMethods = false)
    @ConditionalOnClass(name = "org.springframework.boot.actuate.endpoint.annotation.Endpoint")
    @EnableConfigurationProperties(OperatorProperties.class)
    static class OperatorSecurity {

        private static final Logger log = LoggerFactory.getLogger(OperatorSecurity.class);

        @Bean
        OperatorTokens operatorTokens(OperatorProperties properties) {
            OperatorTokens tokens = OperatorTokens.parse(properties.operators());
            if (tokens.isEmpty()) {
                log.info(
                        "No operators configured (paystream.ops.operators): every management"
                                + " endpoint except health, info and prometheus answers 401");
            } else {
                log.info("{} operator(s) may use the management endpoints", tokens.size());
            }
            return tokens;
        }

        @Bean
        @Order(1)
        SecurityFilterChain operatorSecurityFilterChain(
                HttpSecurity http,
                OperatorTokens tokens,
                ObjectMapper objectMapper,
                ObjectProvider<MeterRegistry> meters,
                Environment environment) {
            RequestMatcher open =
                    new AndRequestMatcher(
                            EndpointRequest.to("health", "info", "prometheus"),
                            request -> "GET".equals(request.getMethod()));
            String basePath =
                    environment.getProperty("management.endpoints.web.base-path", "/actuator");
            var entryPoint = SecurityProblemResponses.entryPoint(objectMapper);
            var accessDenied = SecurityProblemResponses.accessDeniedHandler(objectMapper);
            http.securityMatcher(EndpointRequest.toAnyEndpoint())
                    .csrf(AbstractHttpConfigurer::disable)
                    .httpBasic(AbstractHttpConfigurer::disable)
                    .formLogin(AbstractHttpConfigurer::disable)
                    .logout(AbstractHttpConfigurer::disable)
                    .requestCache(AbstractHttpConfigurer::disable)
                    .anonymous(AbstractHttpConfigurer::disable)
                    .sessionManagement(
                            s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                    .authorizeHttpRequests(auth ->
                            auth.requestMatchers(open)
                                    .permitAll()
                                    .anyRequest()
                                    .hasAuthority(OperatorTokenFilter.AUTHORITY))
                    .addFilterBefore(new OperatorTokenFilter(tokens), AuthorizationFilter.class)
                    .addFilterBefore(
                            new OperatorAudit(open, basePath, meters.getIfAvailable()),
                            SecurityContextHolderFilter.class)
                    .exceptionHandling(e ->
                            e.authenticationEntryPoint(entryPoint)
                                    .accessDeniedHandler(accessDenied));
            return http.build();
        }
    }

    /**
     * A service without an API of its own ({@code paystream.security.passport.enabled=false}, e.g.
     * reconciliation-service): no passport keys to configure, and its application port refuses
     * every request with a 403 problem response. Actuator stays with the operator chain.
     */
    @Bean
    @Order(2)
    @ConditionalOnProperty(name = "paystream.security.passport.enabled", havingValue = "false")
    SecurityFilterChain noApiSecurityFilterChain(HttpSecurity http, ObjectMapper objectMapper) {
        http.csrf(AbstractHttpConfigurer::disable)
                .httpBasic(AbstractHttpConfigurer::disable)
                .formLogin(AbstractHttpConfigurer::disable)
                .logout(AbstractHttpConfigurer::disable)
                .requestCache(AbstractHttpConfigurer::disable)
                .anonymous(AbstractHttpConfigurer::disable)
                .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(auth -> auth.anyRequest().denyAll())
                .exceptionHandling(e ->
                        e.authenticationEntryPoint(
                                        SecurityProblemResponses.entryPoint(objectMapper))
                                .accessDeniedHandler(
                                        SecurityProblemResponses.accessDeniedHandler(
                                                objectMapper)));
        return http.build();
    }

    @Bean
    @Order(2)
    @ConditionalOnMissingBean(name = "passportSecurityFilterChain")
    @ConditionalOnProperty(
            name = "paystream.security.passport.enabled",
            havingValue = "true",
            matchIfMissing = true)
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
                    // Actuator requests never get here: the operator chain (order 1) takes them.
                    auth.requestMatchers("/error")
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
    @ConditionalOnProperty(
            name = "paystream.security.passport.enabled",
            havingValue = "true",
            matchIfMissing = true)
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
