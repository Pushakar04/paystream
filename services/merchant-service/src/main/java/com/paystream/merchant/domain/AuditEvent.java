package com.paystream.merchant.domain;

import com.paystream.common.id.IdPrefix;
import com.paystream.common.id.PublicIds;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Table;
import java.time.Instant;
import java.util.UUID;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

/** Immutable record of a security-relevant action. No setters on purpose. */
@Entity
@Table(name = "audit_events")
public class AuditEvent extends BaseEntity {

    public enum ActorType {
        USER,
        API_KEY,
        SYSTEM
    }

    public enum Action {
        MERCHANT_REGISTERED,
        USER_LOGGED_IN,
        USER_LOGIN_FAILED,
        USER_LOCKED,
        REFRESH_TOKEN_REUSED,
        USER_ADDED,
        USER_ROLE_CHANGED,
        USER_STATUS_CHANGED,
        API_KEY_CREATED,
        API_KEY_ROTATED,
        API_KEY_REVOKED
    }

    @Column(name = "merchant_id", nullable = false, updatable = false)
    private UUID merchantId;

    @Enumerated(EnumType.STRING)
    @JdbcTypeCode(SqlTypes.VARCHAR)
    @Column(name = "actor_type", nullable = false, length = 16, updatable = false)
    private ActorType actorType;

    @Column(name = "actor_id", updatable = false)
    private UUID actorId;

    @Enumerated(EnumType.STRING)
    @JdbcTypeCode(SqlTypes.VARCHAR)
    @Column(name = "action", nullable = false, length = 48, updatable = false)
    private Action action;

    @Column(name = "target_type", length = 32, updatable = false)
    private String targetType;

    @Column(name = "target_id", updatable = false)
    private UUID targetId;

    @Column(name = "ip_address", length = 45, updatable = false)
    private String ipAddress;

    @Column(name = "request_id", length = 64, updatable = false)
    private String requestId;

    /** Serialized JSON object; built by the application from a Map. */
    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "details", updatable = false)
    private String details;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    protected AuditEvent() {}

    public AuditEvent(
            UUID merchantId,
            ActorType actorType,
            UUID actorId,
            Action action,
            String targetType,
            UUID targetId,
            String ipAddress,
            String requestId,
            String detailsJson,
            Instant now) {
        this.merchantId = merchantId;
        this.actorType = actorType;
        this.actorId = actorId;
        this.action = action;
        this.targetType = targetType;
        this.targetId = targetId;
        this.ipAddress = ipAddress;
        this.requestId = requestId;
        this.details = detailsJson;
        this.createdAt = now;
    }

    public String publicId() {
        return PublicIds.encode(IdPrefix.AUDIT_EVENT, getId());
    }

    public UUID getMerchantId() {
        return merchantId;
    }

    public ActorType getActorType() {
        return actorType;
    }

    public UUID getActorId() {
        return actorId;
    }

    public Action getAction() {
        return action;
    }

    public String getTargetType() {
        return targetType;
    }

    public UUID getTargetId() {
        return targetId;
    }

    public String getIpAddress() {
        return ipAddress;
    }

    public String getRequestId() {
        return requestId;
    }

    public String getDetails() {
        return details;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }
}
