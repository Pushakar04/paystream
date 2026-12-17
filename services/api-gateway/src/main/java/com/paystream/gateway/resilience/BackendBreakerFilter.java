package com.paystream.gateway.resilience;

import com.paystream.common.error.ErrorCode;
import com.paystream.gateway.config.GatewayProperties;
import com.paystream.gateway.edge.Problems;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.github.resilience4j.micrometer.tagged.TaggedCircuitBreakerMetrics;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.concurrent.atomic.AtomicBoolean;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.cloud.gateway.filter.GlobalFilter;
import org.springframework.cloud.gateway.route.Route;
import org.springframework.cloud.gateway.support.ServerWebExchangeUtils;
import org.springframework.core.Ordered;
import org.springframework.http.HttpStatusCode;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

/**
 * Step 4 (Phase 11, P11-9): one circuit breaker per backend route, named {@code gateway-<route>}.
 *
 * <p>Why: when payment-service is down, every request through the gateway waits for the connect
 * timeout (1 s) or the response timeout (10 s), holding a connection and a client the whole time.
 * Once most recent calls to that backend failed, the breaker opens and the gateway answers 503 with
 * {@code Retry-After} at once; after {@code open-for} a few trial calls decide whether it closes.
 * Other routes have their own breakers: a payment-service outage doesn't touch the dashboard.
 *
 * <p>What counts as a failure: no connection or a timeout (an error signal from the routing
 * filter), and a 500, 502 or 504 from the backend. Not 4xx: the client's mistake. Not the backend's
 * own 503: it is already a fast, deliberate answer with its own {@code Retry-After}
 * (payment-service sheds confirms that way while reads still work; opening the breaker for it would
 * cut off the reads too).
 *
 * <p>Runs after authentication, rate limiting and the passport: a request the gateway refuses on
 * its own never reaches the backend, so it says nothing about the backend's health.
 */
public class BackendBreakerFilter implements GlobalFilter, Ordered {

    public static final int ORDER = -50;

    private final CircuitBreakerRegistry breakers;
    private final long retryAfterSeconds;

    public BackendBreakerFilter(GatewayProperties.Breaker config, MeterRegistry meters) {
        this.breakers =
                CircuitBreakerRegistry.of(
                        CircuitBreakerConfig.custom()
                                .slidingWindowSize(config.window())
                                .minimumNumberOfCalls(config.minimumCalls())
                                .failureRateThreshold(config.failureRate())
                                .waitDurationInOpenState(config.openFor())
                                .permittedNumberOfCallsInHalfOpenState(config.halfOpenCalls())
                                .automaticTransitionFromOpenToHalfOpenEnabled(false)
                                .build());
        this.retryAfterSeconds = Math.max(1, (config.openFor().toMillis() + 999) / 1000);
        TaggedCircuitBreakerMetrics.ofCircuitBreakerRegistry(breakers).bindTo(meters);
    }

    @Override
    public int getOrder() {
        return ORDER;
    }

    /** The breaker of one route (tests and diagnostics). */
    public CircuitBreaker breaker(String routeId) {
        return breakers.circuitBreaker("gateway-" + routeId);
    }

    /** Back to closed, all statistics forgotten (tests). */
    public void reset() {
        breakers.getAllCircuitBreakers().forEach(CircuitBreaker::reset);
    }

    static boolean failure(HttpStatusCode status) {
        if (status == null) {
            return false;
        }
        int code = status.value();
        return code == 500 || code == 502 || code == 504;
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, GatewayFilterChain chain) {
        Route route = exchange.getAttribute(ServerWebExchangeUtils.GATEWAY_ROUTE_ATTR);
        if (route == null) {
            return chain.filter(exchange);
        }
        CircuitBreaker breaker = breaker(route.getId());
        if (!breaker.tryAcquirePermission()) {
            exchange.getResponse()
                    .getHeaders()
                    .set("Retry-After", Long.toString(retryAfterSeconds));
            return Problems.write(
                    exchange,
                    ErrorCode.SERVICE_UNAVAILABLE,
                    "This part of the API is temporarily unavailable. Retry after "
                            + retryAfterSeconds
                            + " s with the same Idempotency-Key.");
        }
        long start = breaker.getCurrentTimestamp();
        AtomicBoolean recorded = new AtomicBoolean();
        return chain.filter(exchange)
                .doOnSuccess(v -> {
                    if (recorded.compareAndSet(false, true)) {
                        long took = breaker.getCurrentTimestamp() - start;
                        HttpStatusCode status = exchange.getResponse().getStatusCode();
                        if (failure(status)) {
                            breaker.onError(
                                    took,
                                    breaker.getTimestampUnit(),
                                    new BackendFailure(status.value()));
                        } else {
                            breaker.onSuccess(took, breaker.getTimestampUnit());
                        }
                    }
                })
                .doOnError(e -> {
                    if (recorded.compareAndSet(false, true)) {
                        breaker.onError(
                                breaker.getCurrentTimestamp() - start,
                                breaker.getTimestampUnit(),
                                e);
                    }
                })
                .doOnCancel(() -> {
                    // the client went away: says nothing about the backend
                    if (recorded.compareAndSet(false, true)) {
                        breaker.releasePermission();
                    }
                });
    }

    /** A 5xx from the backend, recorded as a failure. */
    static final class BackendFailure extends RuntimeException {
        BackendFailure(int status) {
            super("backend answered " + status, null, false, false);
        }
    }
}
