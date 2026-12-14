package com.paystream.gateway.config;

import com.paystream.gateway.auth.ApiKeyAuthenticator;
import com.paystream.gateway.auth.AuthenticationFilter;
import com.paystream.gateway.auth.PassportFilter;
import com.paystream.gateway.auth.PassportMinter;
import com.paystream.gateway.auth.RevocationListener;
import com.paystream.gateway.auth.UserTokenAuthenticator;
import com.paystream.gateway.ratelimit.RateLimitFilter;
import com.paystream.gateway.ratelimit.TokenBucketRateLimiter;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.connection.ReactiveRedisConnectionFactory;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.RouterFunctions;
import org.springframework.web.reactive.function.server.ServerResponse;

/**
 * Wires the gateway pipeline. Filter order: authenticate (-300), rate limit (-200), passport
 * (-100).
 */
@Configuration(proxyBeanMethods = false)
public class GatewayConfig {

    @Bean
    Clock clock() {
        return Clock.systemUTC();
    }

    @Bean
    PassportMinter passportMinter(GatewayProperties properties, Clock clock) {
        return new PassportMinter(properties.passport(), clock);
    }

    @Bean
    ApiKeyAuthenticator apiKeyAuthenticator(
            GatewayProperties properties,
            ReactiveStringRedisTemplate redis,
            ObjectProvider<WebClient.Builder> webClients,
            PassportMinter passports,
            Clock clock,
            MeterRegistry meters) {
        return new ApiKeyAuthenticator(
                properties,
                redis,
                webClients.getIfAvailable(WebClient::builder),
                passports,
                clock,
                meters);
    }

    @Bean
    UserTokenAuthenticator userTokenAuthenticator(GatewayProperties properties) {
        return new UserTokenAuthenticator(properties);
    }

    @Bean(destroyMethod = "stop")
    RevocationListener revocationListener(
            ReactiveRedisConnectionFactory connectionFactory, ApiKeyAuthenticator apiKeys) {
        return new RevocationListener(connectionFactory, apiKeys);
    }

    @Bean
    AuthenticationFilter authenticationFilter(
            ApiKeyAuthenticator apiKeys, UserTokenAuthenticator userTokens) {
        return new AuthenticationFilter(apiKeys, userTokens);
    }

    @Bean
    TokenBucketRateLimiter tokenBucketRateLimiter(ReactiveStringRedisTemplate redis) {
        return new TokenBucketRateLimiter(redis);
    }

    @Bean
    RateLimitFilter rateLimitFilter(
            TokenBucketRateLimiter limiter, GatewayProperties properties, MeterRegistry meters) {
        return new RateLimitFilter(limiter, properties, meters);
    }

    @Bean
    PassportFilter passportFilter(PassportMinter minter) {
        return new PassportFilter(minter);
    }

    /**
     * Public keys that verify passports. Services fetch this (and refetch on an unknown kid), so
     * the gateway's signing key can be rotated without redeploying them.
     */
    @Bean
    RouterFunction<ServerResponse> passportJwks(PassportMinter minter) {
        return RouterFunctions.route()
                .GET(
                        "/.well-known/passport-jwks.json",
                        request ->
                                ServerResponse.ok()
                                        .contentType(MediaType.APPLICATION_JSON)
                                        .header("Cache-Control", "public, max-age=300")
                                        .bodyValue(minter.publicJwkSet().toJSONObject()))
                .build();
    }
}
