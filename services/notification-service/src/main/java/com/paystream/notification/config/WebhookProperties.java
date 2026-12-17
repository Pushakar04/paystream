package com.paystream.notification.config;

import java.time.Duration;
import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * {@code paystream.webhooks.*} (design §5.3).
 *
 * @param maxEndpoints endpoints per merchant and mode (not counting deleted ones)
 * @param maxRotationOverlap the longest the previous secret may keep signing after a rotation
 * @param allowInsecureLocalUrls local profile only: http://localhost for test-mode endpoints
 * @param secrets the AES-256 key that encrypts signing secrets at rest
 * @param retrySchedule the wait after attempt 1, 2, ...; one more attempt than waits (§2.6)
 * @param jitter each wait × a random factor in [1 - jitter, 1 + jitter]
 * @param disableAfter an endpoint failing continuously this long is disabled (§2.9)
 * @param http the delivery client's limits (§2.8)
 * @param scheduler the claim loop (§2.5)
 */
@ConfigurationProperties("paystream.webhooks")
public record WebhookProperties(
        int maxEndpoints,
        Duration maxRotationOverlap,
        boolean allowInsecureLocalUrls,
        SecretsKey secrets,
        List<Duration> retrySchedule,
        double jitter,
        Duration disableAfter,
        Http http,
        Scheduler scheduler) {

    public record SecretsKey(String key, String keyId) {}

    /**
     * @param timeout the whole request, from connect to the last byte read
     * @param perHost requests in flight to one host
     * @param total requests in flight overall
     */
    public record Http(Duration connectTimeout, Duration timeout, int perHost, int total) {}

    /**
     * @param enabled false in tests that drive the scheduler by hand
     * @param interval the longest wait between two passes (a fan-out wakes it sooner)
     * @param batch at most this many claims per pass
     * @param lease how long a claim is ours; must be longer than {@code http.timeout}
     */
    public record Scheduler(boolean enabled, Duration interval, int batch, Duration lease) {}

    public WebhookProperties {
        if (http != null
                && scheduler != null
                && scheduler.lease().compareTo(http.timeout().plusSeconds(5)) < 0) {
            // A lease that ends while the POST may still be running would send it twice
            // for no reason: the lease must outlast the request plus recording the result.
            throw new IllegalStateException(
                    "paystream.webhooks.scheduler.lease must be at least http.timeout + 5s");
        }
    }
}
