package com.paystream.notification.endpoint;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * A merchant's webhook endpoint (design §4): one row of {@code webhook_endpoints}.
 *
 * <p>The signing secret exists here only encrypted. During a rotation the previous secret is kept
 * (also encrypted) until {@code previousExpiresAt}, and deliveries carry both signatures (10b).
 */
public record Endpoint(
        UUID id,
        UUID merchantId,
        boolean livemode,
        String url,
        String description,
        List<String> enabledEvents,
        Status status,
        DisabledReason disabledReason,
        byte[] secretCiphertext,
        String secretKeyId,
        byte[] previousCiphertext,
        String previousKeyId,
        Instant previousExpiresAt,
        Instant failingSince,
        Instant createdAt,
        Instant updatedAt,
        int version) {

    public enum Status {
        ENABLED,
        DISABLED,
        DELETED
    }

    public enum DisabledReason {
        /** The merchant disabled it ({@code PATCH {"disabled": true}}). */
        MANUAL,
        /** Every attempt failed for {@code disable-after} (10b). */
        FAILING
    }

    /** Is the previous secret still signing at {@code now}? */
    public boolean previousActiveAt(Instant now) {
        return previousExpiresAt != null && previousExpiresAt.isAfter(now);
    }

    Endpoint with(
            String url,
            String description,
            List<String> enabledEvents,
            Status status,
            DisabledReason reason,
            Instant failingSince,
            Instant now) {
        return new Endpoint(
                id,
                merchantId,
                livemode,
                url,
                description,
                enabledEvents,
                status,
                reason,
                secretCiphertext,
                secretKeyId,
                previousCiphertext,
                previousKeyId,
                previousExpiresAt,
                failingSince,
                createdAt,
                now,
                version);
    }

    Endpoint withSecrets(
            byte[] ciphertext,
            String keyId,
            byte[] previous,
            String previousKey,
            Instant previousExpires,
            Instant now) {
        return new Endpoint(
                id,
                merchantId,
                livemode,
                url,
                description,
                enabledEvents,
                status,
                disabledReason,
                ciphertext,
                keyId,
                previous,
                previousKey,
                previousExpires,
                failingSince,
                createdAt,
                now,
                version);
    }
}
