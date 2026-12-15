package com.paystream.authorization.acquirer;

import java.net.URI;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * {@code paystream.acquirer.*} (design §5.4, P7-9).
 *
 * @param connectTimeout not connected within this = the request was never sent = FAILED
 * @param readTimeout no answer within this after sending = UNKNOWN (never re-POSTed)
 * @param notFoundAfter an inquiry's NOT_FOUND means "not processed" only for a request at least
 *     this old; younger, it may still be queued inside the bank (§2.5)
 */
@ConfigurationProperties("paystream.acquirer")
public record AcquirerProperties(
        URI baseUrl,
        String apiKey,
        Duration connectTimeout,
        Duration readTimeout,
        Duration notFoundAfter) {

    public AcquirerProperties {
        if (baseUrl == null || apiKey == null || apiKey.isBlank()) {
            throw new IllegalStateException("paystream.acquirer.base-url and api-key are required");
        }
        if (connectTimeout == null || readTimeout == null || notFoundAfter == null) {
            throw new IllegalStateException("paystream.acquirer timeouts are required");
        }
        // A NOT_FOUND younger than one read timeout can't mean anything: the request may still be
        // in flight. Shorter would turn "slow" into "not processed".
        if (notFoundAfter.compareTo(readTimeout) <= 0) {
            throw new IllegalStateException(
                    "paystream.acquirer.not-found-after must be longer than read-timeout");
        }
    }
}
