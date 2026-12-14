package com.paystream.gateway.ratelimit;

import com.paystream.common.error.ErrorCode;
import com.paystream.gateway.auth.Identity;
import com.paystream.gateway.config.GatewayProperties;
import com.paystream.gateway.config.RoutesConfig;
import com.paystream.gateway.edge.ExchangeAttributes;
import com.paystream.gateway.edge.Problems;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.cloud.gateway.filter.GlobalFilter;
import org.springframework.cloud.gateway.route.Route;
import org.springframework.cloud.gateway.support.ServerWebExchangeUtils;
import org.springframework.core.Ordered;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

/**
 * Step 5: one token per request from the caller's bucket (policy named in the route metadata). Runs
 * after authentication because the bucket belongs to the caller (IP, user or merchant).
 *
 * <p><b>Fails open</b>: if Redis is down, requests are allowed and counted in {@code
 * paystream_ratelimit_fail_open_total}. Losing abuse protection for a few minutes is better than
 * refusing every payment because a protective component is broken.
 */
public class RateLimitFilter implements GlobalFilter, Ordered {

    public static final int ORDER = -200;
    private static final Logger log = LoggerFactory.getLogger(RateLimitFilter.class);

    private final TokenBucketRateLimiter limiter;
    private final GatewayProperties properties;
    private final MeterRegistry meters;

    public RateLimitFilter(
            TokenBucketRateLimiter limiter, GatewayProperties properties, MeterRegistry meters) {
        this.limiter = limiter;
        this.properties = properties;
        this.meters = meters;
    }

    @Override
    public int getOrder() {
        return ORDER;
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, GatewayFilterChain chain) {
        Route route = exchange.getAttribute(ServerWebExchangeUtils.GATEWAY_ROUTE_ATTR);
        Identity identity = exchange.getAttribute(ExchangeAttributes.IDENTITY);
        String policyName =
                route == null ? null : (String) route.getMetadata().get(RoutesConfig.RATE_LIMIT);
        GatewayProperties.RateLimitPolicy policy =
                policyName == null ? null : properties.rateLimits().get(policyName);
        if (policy == null || identity == null) {
            return chain.filter(exchange);
        }
        return limiter.tryConsume(policyName, policy, identity.rateLimitKey())
                .onErrorResume(e -> {
                    log.warn("Rate limiter unavailable, failing open: {}", e.toString());
                    meters.counter("paystream.ratelimit.fail.open").increment();
                    return Mono.just(new TokenBucketRateLimiter.Decision(true, -1, 0));
                })
                .flatMap(decision -> {
                    if (decision.allowed()) {
                        if (decision.remaining() >= 0) {
                            exchange.getResponse()
                                    .getHeaders()
                                    .set(
                                            "X-RateLimit-Remaining",
                                            Long.toString(decision.remaining()));
                        }
                        return chain.filter(exchange);
                    }
                    meters.counter("paystream.ratelimit.rejected", "policy", policyName)
                            .increment();
                    exchange.getResponse()
                            .getHeaders()
                            .set("Retry-After", Long.toString(decision.retryAfterSeconds()));
                    exchange.getResponse().getHeaders().set("X-RateLimit-Remaining", "0");
                    return Problems.write(
                            exchange,
                            ErrorCode.RATE_LIMITED,
                            "Too many requests. Retry after "
                                    + decision.retryAfterSeconds()
                                    + " s.");
                });
    }
}
