package com.paystream.payment.idempotency;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * @param retention how long MySQL remembers a key (blueprint §7.1: 7 days). After that the same key
 *     is treated as new.
 */
@ConfigurationProperties("paystream.idempotency")
public record IdempotencyProperties(@DefaultValue("7d") Duration retention) {

    public IdempotencyProperties {
        if (retention == null || retention.isNegative() || retention.isZero()) {
            throw new IllegalArgumentException("paystream.idempotency.retention must be positive");
        }
    }
}
