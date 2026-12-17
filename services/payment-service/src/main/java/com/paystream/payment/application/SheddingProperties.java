package com.paystream.payment.application;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * {@code paystream.shedding.*} (Phase 11, P11-8): when to stop accepting new money movements
 * because their events can't leave the outbox.
 *
 * @param enabled off in most integration tests, where the relay is off and the outbox never drains
 * @param outboxAge the oldest unpublished event may be this old before confirms, captures and
 *     refunds are refused
 * @param checkInterval how often each instance measures the outbox
 * @param retryAfter what a refused client is told to wait
 */
@ConfigurationProperties("paystream.shedding")
public record SheddingProperties(
        @DefaultValue("true") boolean enabled,
        @DefaultValue("5m") Duration outboxAge,
        @DefaultValue("5s") Duration checkInterval,
        @DefaultValue("30s") Duration retryAfter) {

    public SheddingProperties {
        if (outboxAge.isNegative() || outboxAge.isZero()) {
            throw new IllegalStateException("paystream.shedding.outbox-age must be positive");
        }
        if (retryAfter.toSeconds() < 1) {
            throw new IllegalStateException("paystream.shedding.retry-after must be at least 1s");
        }
    }
}
