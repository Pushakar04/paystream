package com.paystream.merchant.domain;

import com.paystream.common.id.IdPrefix;
import com.paystream.common.id.PublicIds;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Table;
import jakarta.persistence.Version;
import java.time.Instant;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

/** A business that accepts payments through Paystream (the tenant). */
@Entity
@Table(name = "merchants")
public class Merchant extends BaseEntity {

    public enum Status {
        ACTIVE,
        SUSPENDED
    }

    @Column(name = "display_name", nullable = false, length = 100)
    private String displayName;

    @Column(name = "legal_name", length = 200)
    private String legalName;

    @Column(name = "country", nullable = false, columnDefinition = "char(2)")
    private String country;

    @Column(name = "default_currency", nullable = false, columnDefinition = "char(3)")
    private String defaultCurrency;

    @Enumerated(EnumType.STRING)
    @JdbcTypeCode(SqlTypes.VARCHAR)
    @Column(name = "status", nullable = false, length = 16)
    private Status status;

    /** Live keys can only be created once this is true. Set by operations (P2-5), no API yet. */
    @Column(name = "live_mode_enabled", nullable = false)
    private boolean liveModeEnabled;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    @Version
    @Column(name = "version", nullable = false)
    private int version;

    protected Merchant() {}

    public Merchant(
            String displayName,
            String legalName,
            String country,
            String defaultCurrency,
            Instant now) {
        this.displayName = displayName;
        this.legalName = legalName;
        this.country = country;
        this.defaultCurrency = defaultCurrency;
        this.status = Status.ACTIVE;
        this.liveModeEnabled = false;
        this.createdAt = now;
        this.updatedAt = now;
    }

    public String publicId() {
        return PublicIds.encode(IdPrefix.MERCHANT, getId());
    }

    public boolean isActive() {
        return status == Status.ACTIVE;
    }

    public String getDisplayName() {
        return displayName;
    }

    public String getLegalName() {
        return legalName;
    }

    public String getCountry() {
        return country;
    }

    public String getDefaultCurrency() {
        return defaultCurrency;
    }

    public Status getStatus() {
        return status;
    }

    public boolean isLiveModeEnabled() {
        return liveModeEnabled;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public Instant getUpdatedAt() {
        return updatedAt;
    }
}
