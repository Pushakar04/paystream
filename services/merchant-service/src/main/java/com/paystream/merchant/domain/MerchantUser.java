package com.paystream.merchant.domain;

import com.paystream.common.id.IdPrefix;
import com.paystream.common.id.PublicIds;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Table;
import jakarta.persistence.Version;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

/** A person who logs in to the merchant dashboard. */
@Entity
@Table(name = "merchant_users")
public class MerchantUser extends BaseEntity {

    public enum Status {
        ACTIVE,
        DISABLED
    }

    /** Failures allowed before the account is locked. */
    public static final int MAX_FAILURES_BEFORE_LOCK = 5;

    static final Duration FIRST_LOCK = Duration.ofMinutes(1);
    static final Duration MAX_LOCK = Duration.ofMinutes(15);

    @Column(name = "merchant_id", nullable = false, updatable = false)
    private UUID merchantId;

    @Column(name = "email", nullable = false, length = 254)
    private String email;

    @Column(name = "password_hash", nullable = false)
    private String passwordHash;

    @Enumerated(EnumType.STRING)
    @JdbcTypeCode(SqlTypes.VARCHAR)
    @Column(name = "role", nullable = false, length = 16)
    private Role role;

    @Enumerated(EnumType.STRING)
    @JdbcTypeCode(SqlTypes.VARCHAR)
    @Column(name = "status", nullable = false, length = 16)
    private Status status;

    @Column(name = "failed_login_count", nullable = false)
    private int failedLoginCount;

    @Column(name = "locked_until")
    private Instant lockedUntil;

    @Column(name = "last_login_at")
    private Instant lastLoginAt;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    @Version
    @Column(name = "version", nullable = false)
    private int version;

    protected MerchantUser() {}

    public MerchantUser(
            UUID merchantId, String normalizedEmail, String passwordHash, Role role, Instant now) {
        this.merchantId = merchantId;
        this.email = normalizedEmail;
        this.passwordHash = passwordHash;
        this.role = role;
        this.status = Status.ACTIVE;
        this.createdAt = now;
        this.updatedAt = now;
    }

    public String publicId() {
        return PublicIds.encode(IdPrefix.MERCHANT_USER, getId());
    }

    public boolean isActive() {
        return status == Status.ACTIVE;
    }

    public boolean isLocked(Instant now) {
        return lockedUntil != null && lockedUntil.isAfter(now);
    }

    /**
     * Records a wrong password. Every {@value #MAX_FAILURES_BEFORE_LOCK}th consecutive failure
     * locks the account: 1 min, then 2, 4, 8, capped at 15 min. A short, growing lock slows
     * guessing to a crawl while limiting how long an attacker can lock out the real user.
     *
     * @return true if this failure locked the account
     */
    public boolean recordFailedLogin(Instant now) {
        failedLoginCount++;
        updatedAt = now;
        if (failedLoginCount % MAX_FAILURES_BEFORE_LOCK != 0) {
            return false;
        }
        int lockNumber = failedLoginCount / MAX_FAILURES_BEFORE_LOCK; // 1, 2, 3...
        lockedUntil = now.plus(lockDuration(lockNumber));
        return true;
    }

    static Duration lockDuration(int lockNumber) {
        int shift = Math.min(lockNumber - 1, 4); // 2^4 = 16 > 15: avoids overflow
        Duration d = FIRST_LOCK.multipliedBy(1L << shift);
        return d.compareTo(MAX_LOCK) > 0 ? MAX_LOCK : d;
    }

    public void recordSuccessfulLogin(Instant now) {
        failedLoginCount = 0;
        lockedUntil = null;
        lastLoginAt = now;
        updatedAt = now;
    }

    public void changeRole(Role newRole, Instant now) {
        this.role = newRole;
        this.updatedAt = now;
    }

    public void changeStatus(Status newStatus, Instant now) {
        this.status = newStatus;
        this.updatedAt = now;
    }

    public UUID getMerchantId() {
        return merchantId;
    }

    public String getEmail() {
        return email;
    }

    public String getPasswordHash() {
        return passwordHash;
    }

    public Role getRole() {
        return role;
    }

    public Status getStatus() {
        return status;
    }

    public int getFailedLoginCount() {
        return failedLoginCount;
    }

    public Instant getLockedUntil() {
        return lockedUntil;
    }

    public Instant getLastLoginAt() {
        return lastLoginAt;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }
}
