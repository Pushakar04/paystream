package com.paystream.payment.domain;

import com.paystream.common.id.IdPrefix;
import com.paystream.common.id.PublicIds;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Table;
import jakarta.persistence.Version;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

/**
 * A request to give back part or all of a captured payment (Phase 9 design §2.2).
 *
 * <p>Only {@link Payment#reserveRefund} creates one: the payment decides whether the amount is
 * available, and reserves it, in the same transaction that inserts this row. A refund never changes
 * the payment's counters itself; when it ends, {@link Payment#refundSucceeded} or {@link
 * Payment#refundFailed} does, so the rule {@code refunded + pending <= captured} lives in one
 * class.
 *
 * <p>{@code sequence} is its number within the payment (1, 2, ...): the bank knows it as {@code
 * <payment>:refund:<sequence>} (P9-4). A failed refund is never retried under a new number; the
 * merchant creates a new refund.
 */
@Entity
@Table(name = "refunds")
public class Refund extends BaseEntity {

    @Column(name = "payment_id", nullable = false, updatable = false)
    private UUID paymentId;

    @Column(name = "merchant_id", nullable = false, updatable = false)
    private UUID merchantId;

    @Column(name = "livemode", nullable = false, updatable = false)
    private boolean livemode;

    @Column(name = "sequence", nullable = false, updatable = false)
    private int sequence;

    @Column(name = "amount", nullable = false, updatable = false)
    private long amount;

    @Enumerated(EnumType.STRING)
    @JdbcTypeCode(SqlTypes.CHAR)
    @Column(name = "currency", nullable = false, columnDefinition = "char(3)", updatable = false)
    private Currency currency;

    @Enumerated(EnumType.STRING)
    @JdbcTypeCode(SqlTypes.VARCHAR)
    @Column(name = "reason", length = 32, updatable = false)
    private RefundReason reason;

    @Enumerated(EnumType.STRING)
    @JdbcTypeCode(SqlTypes.VARCHAR)
    @Column(name = "status", nullable = false, length = 16)
    private RefundStatus status;

    @Column(name = "failure_code", length = 48)
    private String failureCode;

    /** A flat JSON object of strings, serialized by the application. */
    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "metadata", updatable = false)
    private String metadata;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "completed_at")
    private Instant completedAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    @Version
    @Column(name = "version", nullable = false)
    private int version;

    protected Refund() {}

    /** Package-private: only {@link Payment#reserveRefund} creates refunds. */
    static Refund pending(
            Payment payment,
            int sequence,
            long amount,
            RefundReason reason,
            String metadataJson,
            Instant now) {
        Refund r = new Refund();
        r.paymentId = Objects.requireNonNull(payment.getId(), "paymentId");
        r.merchantId = payment.getMerchantId();
        r.livemode = payment.isLivemode();
        r.sequence = sequence;
        r.amount = amount;
        r.currency = payment.getCurrency();
        r.reason = reason;
        r.metadata = metadataJson;
        r.status = RefundStatus.PENDING;
        r.createdAt = now;
        r.updatedAt = now;
        return r;
    }

    void succeeded(Instant now) {
        complete(RefundStatus.SUCCEEDED, now);
    }

    void failed(String code, Instant now) {
        this.failureCode = Objects.requireNonNull(code, "code");
        complete(RefundStatus.FAILED, now);
    }

    private void complete(RefundStatus target, Instant now) {
        if (status != RefundStatus.PENDING) {
            throw new IllegalStateException(
                    "Refund " + publicId() + " is " + status + " and can't become " + target);
        }
        this.status = target;
        this.completedAt = now;
        this.updatedAt = now;
    }

    public String publicId() {
        return PublicIds.encode(IdPrefix.REFUND, getId());
    }

    public Money amount() {
        return Money.of(amount, currency);
    }

    public UUID getPaymentId() {
        return paymentId;
    }

    public UUID getMerchantId() {
        return merchantId;
    }

    public boolean isLivemode() {
        return livemode;
    }

    public int getSequence() {
        return sequence;
    }

    public Currency getCurrency() {
        return currency;
    }

    public RefundReason getReason() {
        return reason;
    }

    public RefundStatus getStatus() {
        return status;
    }

    public String getFailureCode() {
        return failureCode;
    }

    public String getMetadataJson() {
        return metadata;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public Instant getCompletedAt() {
        return completedAt;
    }

    public Instant getUpdatedAt() {
        return updatedAt;
    }

    public int getVersion() {
        return version;
    }
}
