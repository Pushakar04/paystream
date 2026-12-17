package com.paystream.simulator.acquirer;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * {@code simulator.*}.
 *
 * @param apiKey the key callers send in {@code X-Api-Key}
 * @param latencyMin lower bound of the random delay added to every call
 * @param latencyMax upper bound of that delay
 * @param slowDelay how long the {@code tok_*timeout*} tokens take: set it longer than the caller's
 *     read timeout
 * @param filesDir where the daily activity files go (Phase 9c, design §2.7); blank = memory only
 */
@ConfigurationProperties("simulator")
public record SimulatorProperties(
        String apiKey,
        Duration latencyMin,
        Duration latencyMax,
        Duration slowDelay,
        String filesDir) {

    public SimulatorProperties {
        if (apiKey == null || apiKey.length() < 16) {
            throw new IllegalStateException("simulator.api-key must be at least 16 characters");
        }
        if (latencyMin == null || latencyMax == null || slowDelay == null) {
            throw new IllegalStateException("simulator latency settings are required");
        }
        if (latencyMin.isNegative() || latencyMax.compareTo(latencyMin) < 0) {
            throw new IllegalStateException("simulator: 0 <= latency-min <= latency-max");
        }
    }
}
