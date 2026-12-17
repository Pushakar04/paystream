package com.paystream.notification.config;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * {@code paystream.webhooks.*} (design §5.3). 10a uses the endpoint settings; the delivery settings
 * (retry schedule, HTTP limits, scheduler) arrive with 10b.
 *
 * @param maxEndpoints endpoints per merchant and mode (not counting deleted ones)
 * @param maxRotationOverlap the longest the previous secret may keep signing after a rotation
 * @param allowInsecureLocalUrls local profile only: http://localhost for test-mode endpoints
 * @param secrets the AES-256 key that encrypts signing secrets at rest
 */
@ConfigurationProperties("paystream.webhooks")
public record WebhookProperties(
        int maxEndpoints,
        Duration maxRotationOverlap,
        boolean allowInsecureLocalUrls,
        SecretsKey secrets) {

    public record SecretsKey(String key, String keyId) {}
}
