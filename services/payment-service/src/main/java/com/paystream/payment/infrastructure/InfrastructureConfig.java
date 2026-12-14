package com.paystream.payment.infrastructure;

import java.time.Clock;
import java.time.Duration;
import org.springframework.boot.jackson.autoconfigure.JsonMapperBuilderCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.cfg.CoercionAction;
import tools.jackson.databind.cfg.CoercionInputShape;
import tools.jackson.databind.type.LogicalType;

@Configuration(proxyBeanMethods = false)
public class InfrastructureConfig {

    /**
     * Microsecond ticks: MySQL {@code DATETIME(6)} stores microseconds, so a value returned at
     * creation equals the value read back later.
     */
    @Bean
    Clock clock() {
        return Clock.tick(Clock.systemUTC(), Duration.ofNanos(1_000));
    }

    /**
     * Strict JSON for a money API. Lenient parsing turns client bugs into wrong amounts:
     *
     * <ul>
     *   <li>{@code "amount": 12.5} must not become 12 (Jackson truncates by default);
     *   <li>{@code "amount": "125000"} must not be guessed into a number;
     *   <li>an unknown field ({@code "amout"}, or {@code "confirm"} before Phase 6) must not be
     *       silently ignored.
     * </ul>
     */
    @Bean
    JsonMapperBuilderCustomizer strictJson() {
        return builder ->
                builder.enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
                        .disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT)
                        .withCoercionConfig(
                                LogicalType.Integer,
                                c ->
                                        c.setCoercion(
                                                        CoercionInputShape.String,
                                                        CoercionAction.Fail)
                                                .setCoercion(
                                                        CoercionInputShape.Float,
                                                        CoercionAction.Fail));
    }
}
