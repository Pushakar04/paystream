package com.paystream.authorization.acquirer;

import com.paystream.authorization.acquirer.AcquirerOutcome.Failed;
import com.paystream.authorization.acquirer.AcquirerOutcome.Unknown;
import com.paystream.events.authorization.OperationFailureCode;
import io.github.resilience4j.bulkhead.Bulkhead;
import io.github.resilience4j.bulkhead.BulkheadConfig;
import io.github.resilience4j.bulkhead.BulkheadRegistry;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig.SlidingWindowType;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.github.resilience4j.micrometer.tagged.TaggedBulkheadMetrics;
import io.github.resilience4j.micrometer.tagged.TaggedCircuitBreakerMetrics;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;

/**
 * The acquirer's two circuit breakers and the inquiry bulkhead (Phase 11 design §2.2, §2.4). Built
 * by hand from {@link ResilienceProperties}, with Resilience4j's core modules (P11-1): no
 * annotations, because what counts as a failure is decided from an {@link AcquirerOutcome}, which
 * is a value, not an exception.
 *
 * <p>Metrics: {@code resilience4j_circuitbreaker_*{name}} and {@code
 * resilience4j_bulkhead_*{name}}.
 */
public final class AcquirerResilience {

    static final String OPERATIONS = "acquirer-operations";
    static final String STATUS = "acquirer-status";
    static final String INQUIRIES = "acquirer-inquiries";

    private final CircuitBreaker operations;
    private final CircuitBreaker status;
    private final Bulkhead inquiries;
    private final int connectRetries;

    private AcquirerResilience(
            CircuitBreaker operations, CircuitBreaker status, Bulkhead inquiries, int retries) {
        this.operations = operations;
        this.status = status;
        this.inquiries = inquiries;
        this.connectRetries = retries;
    }

    public static AcquirerResilience of(ResilienceProperties properties, MeterRegistry meters) {
        CircuitBreakerRegistry breakers = CircuitBreakerRegistry.ofDefaults();
        BulkheadRegistry bulkheads = BulkheadRegistry.ofDefaults();
        TaggedCircuitBreakerMetrics.ofCircuitBreakerRegistry(breakers).bindTo(meters);
        TaggedBulkheadMetrics.ofBulkheadRegistry(bulkheads).bindTo(meters);
        return new AcquirerResilience(
                breakers.circuitBreaker(OPERATIONS, config(properties.operations())),
                breakers.circuitBreaker(STATUS, config(properties.status())),
                bulkheads.bulkhead(
                        INQUIRIES,
                        BulkheadConfig.custom()
                                .maxConcurrentCalls(properties.inquiryBulkhead())
                                .maxWaitDuration(Duration.ZERO) // full: answer at once
                                .build()),
                properties.connectRetries());
    }

    private static CircuitBreakerConfig config(ResilienceProperties.Breaker b) {
        return CircuitBreakerConfig.custom()
                .slidingWindowType(SlidingWindowType.COUNT_BASED)
                .slidingWindowSize(b.window())
                .minimumNumberOfCalls(b.minimumCalls())
                .failureRateThreshold(b.failureRate())
                .slowCallDurationThreshold(b.slowCall())
                .slowCallRateThreshold(b.slowCallRate())
                .waitDurationInOpenState(b.openFor())
                .permittedNumberOfCallsInHalfOpenState(b.halfOpenCalls())
                // open → half-open on the next call after openFor, not on a timer thread
                .automaticTransitionFromOpenToHalfOpenEnabled(false)
                .build();
    }

    /**
     * Whether a call's result says the bank (or the way to it) is in trouble (P11-3): it couldn't
     * be reached, didn't answer in time, dropped the connection, answered 5xx or something we can't
     * read, or asked us to slow down (429). A decline, a refusal of our request (4xx), and "not
     * found" from an inquiry are answers from a working bank: successes for the breaker.
     */
    static boolean isFailure(AcquirerOutcome outcome, int httpStatus) {
        return switch (outcome) {
            case Unknown u -> true;
            case Failed f ->
                    f.code() == OperationFailureCode.ACQUIRER_UNREACHABLE || httpStatus == 429;
            default -> httpStatus == 429;
        };
    }

    CircuitBreaker breaker(boolean inquiry) {
        return inquiry ? status : operations;
    }

    Bulkhead inquiries() {
        return inquiries;
    }

    int connectRetries() {
        return connectRetries;
    }

    /** For tests and the runbook: the operations breaker. */
    public CircuitBreaker operations() {
        return operations;
    }

    /** For tests and the runbook: the status breaker. */
    public CircuitBreaker status() {
        return status;
    }

    /** Tests: every breaker closed with an empty window. */
    public void reset() {
        operations.reset();
        status.reset();
    }
}
