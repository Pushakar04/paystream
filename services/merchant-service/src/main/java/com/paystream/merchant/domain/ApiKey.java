package com.paystream.merchant.domain;

import com.paystream.common.error.ErrorCode;
import com.paystream.common.error.PaystreamException;
import com.paystream.common.id.IdPrefix;
import com.paystream.common.id.PublicIds;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Table;
import java.time.Instant;
import java.util.Locale;
import java.util.UUID;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

/**
 * A server-to-server credential. Only the HMAC of the secret is stored; the plaintext key exists
 * once, in the creation response.
 *
 * <p>State machine: {@code ACTIVE -> EXPIRING (rotation with a grace period) -> (expired by time)}
 * and {@code ACTIVE | EXPIRING -> REVOKED}. REVOKED is terminal.
 */
@Entity
@Table(name = "api_keys")
public class ApiKey extends BaseEntity {

    public enum Mode {
        TEST,
        LIVE;

        public String lower() {
            return name().toLowerCase(Locale.ROOT);
        }

        public static Mode fromLower(String value) {
            return switch (value) {
                case "test" -> TEST;
                case "live" -> LIVE;
                default ->
                        throw new PaystreamException(
                                ErrorCode.VALIDATION_FAILED, "mode must be 'test' or 'live'");
            };
        }
    }

    public enum Status {
        ACTIVE,
        EXPIRING,
        REVOKED
    }

    @Column(name = "merchant_id", nullable = false, updatable = false)
    private UUID merchantId;

    @Enumerated(EnumType.STRING)
    @JdbcTypeCode(SqlTypes.VARCHAR)
    @Column(name = "mode", nullable = false, length = 4, updatable = false)
    private Mode mode;

    @Column(name = "key_prefix", nullable = false, columnDefinition = "char(12)", updatable = false)
    private String keyPrefix;

    @Column(name = "secret_hash", nullable = false, columnDefinition = "char(64)")
    private String secretHash;

    @Column(name = "pepper_version", nullable = false)
    private short pepperVersion;

    @Column(name = "name", nullable = false, length = 64)
    private String name;

    @Enumerated(EnumType.STRING)
    @JdbcTypeCode(SqlTypes.VARCHAR)
    @Column(name = "status", nullable = false, length = 16)
    private Status status;

    @Column(name = "expires_at")
    private Instant expiresAt;

    @Column(name = "last_used_at")
    private Instant lastUsedAt;

    @Column(name = "created_by", nullable = false, updatable = false)
    private UUID createdBy;

    @Column(name = "replaced_by")
    private UUID replacedBy;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "revoked_at")
    private Instant revokedAt;

    @Column(name = "revoked_by")
    private UUID revokedBy;

    protected ApiKey() {}

    public ApiKey(
            UUID merchantId,
            Mode mode,
            String keyPrefix,
            String secretHash,
            int pepperVersion,
            String name,
            UUID createdBy,
            Instant now) {
        this.merchantId = merchantId;
        this.mode = mode;
        this.keyPrefix = keyPrefix;
        this.secretHash = secretHash;
        this.pepperVersion = (short) pepperVersion;
        this.name = name;
        this.status = Status.ACTIVE;
        this.createdBy = createdBy;
        this.createdAt = now;
    }

    public String publicId() {
        return PublicIds.encode(IdPrefix.API_KEY, getId());
    }

    /** Whether the key may authenticate a request at {@code now}. */
    public boolean isUsable(Instant now) {
        return switch (status) {
            case ACTIVE -> true;
            case EXPIRING -> expiresAt.isAfter(now);
            case REVOKED -> false;
        };
    }

    /** Status as shown to merchants: an EXPIRING key past its expiry is reported as EXPIRED. */
    public String displayStatus(Instant now) {
        return status == Status.EXPIRING && !expiresAt.isAfter(now) ? "EXPIRED" : status.name();
    }

    /** Rotation: this key keeps working until {@code expiresAt}, then stops. */
    public void expireAt(Instant expiresAt, UUID replacedBy) {
        if (status != Status.ACTIVE) {
            throw new PaystreamException(
                    ErrorCode.INVALID_STATE_TRANSITION, "Only an ACTIVE key can be rotated.");
        }
        this.status = Status.EXPIRING;
        this.expiresAt = expiresAt;
        this.replacedBy = replacedBy;
    }

    /** Idempotent: revoking a revoked key changes nothing. */
    public boolean revoke(UUID by, Instant now) {
        if (status == Status.REVOKED) {
            return false;
        }
        this.status = Status.REVOKED;
        this.revokedAt = now;
        this.revokedBy = by;
        return true;
    }

    public UUID getMerchantId() {
        return merchantId;
    }

    public Mode getMode() {
        return mode;
    }

    public String getKeyPrefix() {
        return keyPrefix;
    }

    public String getSecretHash() {
        return secretHash;
    }

    public int getPepperVersion() {
        return pepperVersion;
    }

    public String getName() {
        return name;
    }

    public Status getStatus() {
        return status;
    }

    public Instant getExpiresAt() {
        return expiresAt;
    }

    public Instant getLastUsedAt() {
        return lastUsedAt;
    }

    public UUID getReplacedBy() {
        return replacedBy;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public Instant getRevokedAt() {
        return revokedAt;
    }
}
