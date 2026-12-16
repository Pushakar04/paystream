package com.paystream.payment.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.FetchType;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.Table;
import java.time.Instant;
import java.util.UUID;
import org.hibernate.annotations.Immutable;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

/**
 * One row of {@code payment_status_history}: append-only, never updated. Created only by {@link
 * Payment}, in the same transaction as the status change it records, so the two can't disagree.
 */
@Entity
@Immutable
@Table(name = "payment_status_history")
public class StatusChange {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "payment_id", nullable = false, updatable = false)
    private Payment payment;

    @Enumerated(EnumType.STRING)
    @JdbcTypeCode(SqlTypes.VARCHAR)
    @Column(name = "from_status", length = 32, updatable = false)
    private PaymentStatus fromStatus;

    @Enumerated(EnumType.STRING)
    @JdbcTypeCode(SqlTypes.VARCHAR)
    @Column(name = "to_status", nullable = false, length = 32, updatable = false)
    private PaymentStatus toStatus;

    @Column(name = "reason", length = 64, updatable = false)
    private String reason;

    @Enumerated(EnumType.STRING)
    @JdbcTypeCode(SqlTypes.VARCHAR)
    @Column(name = "actor_type", nullable = false, length = 16, updatable = false)
    private Actor.Type actorType;

    @Column(name = "actor_id", updatable = false)
    private UUID actorId;

    @Column(name = "causation_event_id", updatable = false)
    private UUID causationEventId;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    protected StatusChange() {}

    StatusChange(
            Payment payment,
            PaymentStatus from,
            PaymentStatus to,
            String reason,
            Actor actor,
            Instant at,
            UUID causationEventId) {
        this.payment = payment;
        this.causationEventId = causationEventId;
        this.fromStatus = from;
        this.toStatus = to;
        this.reason = reason;
        this.actorType = actor.type();
        this.actorId = actor.id();
        this.createdAt = at;
    }

    public PaymentStatus fromStatus() {
        return fromStatus;
    }

    public PaymentStatus toStatus() {
        return toStatus;
    }

    public String reason() {
        return reason;
    }

    public Actor actor() {
        return new Actor(actorType, actorId);
    }

    /** The event that caused this change (an acquirer reply), or null for an API call. */
    public UUID causationEventId() {
        return causationEventId;
    }

    public Instant createdAt() {
        return createdAt;
    }
}
