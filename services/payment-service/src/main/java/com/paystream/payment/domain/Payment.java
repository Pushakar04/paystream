package com.paystream.payment.domain;

import com.paystream.common.error.ErrorCode;
import com.paystream.common.error.PaystreamException;
import com.paystream.common.id.IdPrefix;
import com.paystream.common.id.PublicIds;
import jakarta.persistence.CascadeType;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.FetchType;
import jakarta.persistence.OneToMany;
import jakarta.persistence.Table;
import jakarta.persistence.Version;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

/**
 * The payment aggregate: a merchant's intention to collect an amount, and everything that happens
 * to it afterwards.
 *
 * <p>All status changes go through {@link #transitionTo}, which asks {@link PaymentStateMachine},
 * updates timestamps and appends a {@link StatusChange}, so a status never changes without its
 * history entry. {@code version} gives optimistic locking: a concurrent change makes the second
 * {@code UPDATE ... WHERE version = ?} match zero rows (Phase 3 design §2.4).
 *
 * <p>Phase 3 implements creation, cancellation and expiry. Authorization, capture and refunds add
 * their methods (and use the amount columns) in Phases 6 and 9.
 */
@Entity
@Table(name = "payments")
public class Payment extends BaseEntity {

    @Column(name = "merchant_id", nullable = false, updatable = false)
    private UUID merchantId;

    @Column(name = "livemode", nullable = false, updatable = false)
    private boolean livemode;

    @Enumerated(EnumType.STRING)
    @JdbcTypeCode(SqlTypes.VARCHAR)
    @Column(name = "status", nullable = false, length = 32)
    private PaymentStatus status;

    @Column(name = "amount", nullable = false, updatable = false)
    private long amount;

    @Enumerated(EnumType.STRING)
    @JdbcTypeCode(SqlTypes.CHAR)
    @Column(name = "currency", nullable = false, columnDefinition = "char(3)", updatable = false)
    private Currency currency;

    @Enumerated(EnumType.STRING)
    @JdbcTypeCode(SqlTypes.VARCHAR)
    @Column(name = "capture_method", nullable = false, length = 16, updatable = false)
    private CaptureMethod captureMethod;

    @Column(name = "amount_authorized", nullable = false)
    private long amountAuthorized;

    @Column(name = "amount_captured", nullable = false)
    private long amountCaptured;

    @Column(name = "amount_refunded", nullable = false)
    private long amountRefunded;

    @Column(name = "payment_method_type", nullable = false, length = 16, updatable = false)
    private String paymentMethodType;

    @Column(name = "payment_method_token", nullable = false, length = 64, updatable = false)
    private String paymentMethodToken;

    @Column(name = "card_brand", length = 16)
    private String cardBrand;

    @Column(name = "card_last4", columnDefinition = "char(4)")
    private String cardLast4;

    @Column(name = "merchant_reference", length = 64, updatable = false)
    private String merchantReference;

    @Column(name = "description", length = 255, updatable = false)
    private String description;

    @Column(name = "customer_reference", length = 64, updatable = false)
    private String customerReference;

    /** A flat JSON object of strings, serialized by the application. */
    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "metadata", updatable = false)
    private String metadata;

    @Enumerated(EnumType.STRING)
    @JdbcTypeCode(SqlTypes.VARCHAR)
    @Column(name = "cancellation_reason", length = 32)
    private CancellationReason cancellationReason;

    @Column(name = "failure_code", length = 48)
    private String failureCode;

    @Column(name = "failure_message", length = 255)
    private String failureMessage;

    @Column(name = "acquirer_reference", length = 64)
    private String acquirerReference;

    @Column(name = "expires_at", nullable = false, updatable = false)
    private Instant expiresAt;

    @Column(name = "authorized_at")
    private Instant authorizedAt;

    @Column(name = "captured_at")
    private Instant capturedAt;

    @Column(name = "cancelled_at")
    private Instant cancelledAt;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    @Version
    @Column(name = "version", nullable = false)
    private int version;

    /**
     * Append-only. A {@code List} without an order column is a Hibernate "bag": adding to it does
     * not load the existing rows, so a status change costs one INSERT, not a SELECT of the history.
     */
    @OneToMany(mappedBy = "payment", cascade = CascadeType.PERSIST, fetch = FetchType.LAZY)
    private List<StatusChange> history = new ArrayList<>();

    protected Payment() {}

    /** What a merchant asks for; validated by the application layer before it gets here. */
    public record Details(
            Money amount,
            CaptureMethod captureMethod,
            String paymentMethodType,
            String paymentMethodToken,
            String merchantReference,
            String description,
            String customerReference,
            String metadataJson) {

        public Details {
            Objects.requireNonNull(amount, "amount");
            Objects.requireNonNull(captureMethod, "captureMethod");
            Objects.requireNonNull(paymentMethodType, "paymentMethodType");
            Objects.requireNonNull(paymentMethodToken, "paymentMethodToken");
            if (amount.isZero()) {
                throw new IllegalArgumentException("A payment needs a positive amount");
            }
        }
    }

    public static Payment create(
            UUID merchantId,
            boolean livemode,
            Details details,
            Actor actor,
            Instant now,
            Duration expireAfter) {
        Payment p = new Payment();
        p.merchantId = Objects.requireNonNull(merchantId, "merchantId");
        p.livemode = livemode;
        p.amount = details.amount().minorUnits();
        p.currency = details.amount().currency();
        p.captureMethod = details.captureMethod();
        p.paymentMethodType = details.paymentMethodType();
        p.paymentMethodToken = details.paymentMethodToken();
        p.merchantReference = details.merchantReference();
        p.description = details.description();
        p.customerReference = details.customerReference();
        p.metadata = details.metadataJson();
        p.createdAt = now;
        p.updatedAt = now;
        p.expiresAt = now.plus(expireAfter);
        p.status = PaymentStatus.CREATED;
        p.history.add(new StatusChange(p, null, PaymentStatus.CREATED, "created", actor, now));
        return p;
    }

    /** Merchant cancels a payment that hasn't been authorized (Phase 7 adds voiding AUTHORIZED). */
    public void cancel(CancellationReason reason, Actor actor, Instant now) {
        Objects.requireNonNull(reason, "reason");
        if (status != PaymentStatus.CREATED) {
            throw illegal(PaymentStatus.CANCELLED);
        }
        transitionTo(PaymentStatus.CANCELLED, reason.apiValue(), actor, now);
        this.cancellationReason = reason;
        this.cancelledAt = now;
    }

    /** The merchant never confirmed it in time. Only the ExpirySweeper calls this. */
    public void expire(Instant now) {
        if (status != PaymentStatus.CREATED) {
            throw illegal(PaymentStatus.EXPIRED);
        }
        if (now.isBefore(expiresAt)) {
            throw new IllegalStateException(
                    "Payment " + publicId() + " expires at " + expiresAt + ", not before");
        }
        transitionTo(PaymentStatus.EXPIRED, "expired", Actor.system(), now);
    }

    private void transitionTo(PaymentStatus target, String reason, Actor actor, Instant now) {
        if (!PaymentStateMachine.canTransition(status, target)) {
            throw illegal(target);
        }
        history.add(new StatusChange(this, status, target, reason, actor, now));
        this.status = target;
        this.updatedAt = now;
    }

    private PaystreamException illegal(PaymentStatus target) {
        return new PaystreamException(
                ErrorCode.INVALID_STATE_TRANSITION,
                "Payment is " + status + " and can't become " + target + ".");
    }

    public String publicId() {
        return PublicIds.encode(IdPrefix.PAYMENT, getId());
    }

    public Money amount() {
        return Money.of(amount, currency);
    }

    /** What could still be captured: only an AUTHORIZED payment has any. Derived, not stored. */
    public Money amountCapturable() {
        return status == PaymentStatus.AUTHORIZED
                ? Money.of(amountAuthorized - amountCaptured, currency)
                : Money.zero(currency);
    }

    public Money amountCaptured() {
        return Money.of(amountCaptured, currency);
    }

    public Money amountRefunded() {
        return Money.of(amountRefunded, currency);
    }

    /** Status changes made in this unit of work (and, once loaded, earlier ones). Read-only. */
    public List<StatusChange> history() {
        return Collections.unmodifiableList(history);
    }

    public UUID getMerchantId() {
        return merchantId;
    }

    public boolean isLivemode() {
        return livemode;
    }

    public PaymentStatus getStatus() {
        return status;
    }

    public Currency getCurrency() {
        return currency;
    }

    public CaptureMethod getCaptureMethod() {
        return captureMethod;
    }

    public String getPaymentMethodType() {
        return paymentMethodType;
    }

    public String getPaymentMethodToken() {
        return paymentMethodToken;
    }

    public String getCardBrand() {
        return cardBrand;
    }

    public String getCardLast4() {
        return cardLast4;
    }

    public String getMerchantReference() {
        return merchantReference;
    }

    public String getDescription() {
        return description;
    }

    public String getCustomerReference() {
        return customerReference;
    }

    public String getMetadataJson() {
        return metadata;
    }

    public CancellationReason getCancellationReason() {
        return cancellationReason;
    }

    public String getFailureCode() {
        return failureCode;
    }

    public String getFailureMessage() {
        return failureMessage;
    }

    public Instant getExpiresAt() {
        return expiresAt;
    }

    public Instant getCancelledAt() {
        return cancelledAt;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public Instant getUpdatedAt() {
        return updatedAt;
    }

    public int getVersion() {
        return version;
    }
}
