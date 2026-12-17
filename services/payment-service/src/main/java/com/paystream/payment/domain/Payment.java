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
 * <p>Phase 3: creation, cancellation, expiry. Phase 7: confirmation and the acquirer's outcomes
 * (authorization, capture). Those are applied by the saga, one method per status transition; each
 * checks its own invariants (amounts, currency) so a wrong reply can't corrupt the payment.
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

    /** Refunds the bank hasn't answered yet: already reserved, so never refundable twice. */
    @Column(name = "amount_refund_pending", nullable = false)
    private long amountRefundPending;

    /** How many refunds this payment has had: the last one's sequence (P9-4). */
    @Column(name = "refund_count", nullable = false)
    private int refundCount;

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

    @Column(name = "authorization_code", length = 16)
    private String authorizationCode;

    /** When the state the payment waits in runs out: CREATED 30 min, AUTHORIZED 7 days (P7-11). */
    @Column(name = "expires_at", nullable = false)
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
        p.history.add(
                new StatusChange(p, null, PaymentStatus.CREATED, "created", actor, now, null));
        return p;
    }

    /** Merchant cancels a payment that hasn't been authorized (Phase 7 adds voiding AUTHORIZED). */
    /**
     * The merchant cancels. From {@code CREATED} nothing was reserved; from {@code AUTHORIZED} the
     * hold on the card must be released: the caller starts the void (Phase 7 P7-6). Anything in
     * flight (pending, unknown) can't be cancelled until its outcome lands (semantic lock, §5.1).
     *
     * @return true when a hold must be released (the payment was AUTHORIZED)
     */
    public boolean cancel(CancellationReason reason, Actor actor, Instant now) {
        Objects.requireNonNull(reason, "reason");
        if (status != PaymentStatus.CREATED && status != PaymentStatus.AUTHORIZED) {
            throw illegal(PaymentStatus.CANCELLED);
        }
        boolean holdToRelease = status == PaymentStatus.AUTHORIZED;
        transitionTo(PaymentStatus.CANCELLED, reason.apiValue(), actor, now, null);
        this.cancellationReason = reason;
        this.cancelledAt = now;
        return holdToRelease;
    }

    /**
     * The state the payment waited in ran out (P7-11): never confirmed ({@code CREATED}, 30 min) or
     * authorized but never captured ({@code AUTHORIZED}, 7 days; the caller voids the hold). Only
     * the ExpirySweeper calls this.
     *
     * @return true when a hold must be released (the payment was AUTHORIZED)
     */
    public boolean expire(Instant now) {
        if (status != PaymentStatus.CREATED && status != PaymentStatus.AUTHORIZED) {
            throw illegal(PaymentStatus.EXPIRED);
        }
        if (now.isBefore(expiresAt)) {
            throw new IllegalStateException(
                    "Payment " + publicId() + " expires at " + expiresAt + ", not before");
        }
        boolean holdToRelease = status == PaymentStatus.AUTHORIZED;
        transitionTo(PaymentStatus.EXPIRED, "expired", Actor.system(), now, null);
        return holdToRelease;
    }

    // --- Phase 7: confirmation and the acquirer's outcomes
    // ----------------------------------------

    /**
     * The merchant sends the payment to the acquirer. Past {@code expires_at} it is expired even if
     * the sweeper hasn't run yet (the Phase 3 promise): 422, not 409.
     */
    public void confirm(Actor actor, Instant now) {
        if (status == PaymentStatus.CREATED && !now.isBefore(expiresAt)) {
            throw new PaystreamException(
                    ErrorCode.PAYMENT_EXPIRED,
                    "Payment expired at " + expiresAt + " and can no longer be confirmed.");
        }
        transitionTo(PaymentStatus.AUTHORIZATION_PENDING, "confirmed", actor, now, null);
    }

    /** What the acquirer approved. */
    public record Authorization(
            long amount,
            Currency currency,
            String authorizationCode,
            String acquirerReference,
            String cardBrand,
            String cardLast4) {}

    /**
     * The acquirer approved: the hold now exists. {@code expires_at} becomes the authorization's
     * validity (P7-11).
     */
    public void authorized(Authorization a, Instant now, Duration validity, UUID causation) {
        if (a.currency() != currency || a.amount() <= 0 || a.amount() > amount) {
            throw new IllegalStateException(
                    "Acquirer authorized "
                            + a.amount()
                            + " "
                            + a.currency()
                            + " for a payment of "
                            + amount
                            + " "
                            + currency);
        }
        transitionTo(PaymentStatus.AUTHORIZED, "authorized", Actor.system(), now, causation);
        this.amountAuthorized = a.amount();
        this.authorizationCode = a.authorizationCode();
        this.acquirerReference = a.acquirerReference();
        this.cardBrand = a.cardBrand();
        this.cardLast4 = a.cardLast4();
        this.authorizedAt = now;
        this.expiresAt = now.plus(validity);
    }

    public void declined(String code, Instant now, UUID causation) {
        transitionTo(PaymentStatus.DECLINED, "declined", Actor.system(), now, causation);
        this.failureCode = Objects.requireNonNull(code, "code");
    }

    public void failed(String code, Instant now, UUID causation) {
        transitionTo(PaymentStatus.FAILED, "failed", Actor.system(), now, causation);
        this.failureCode = Objects.requireNonNull(code, "code");
    }

    public void outcomeUnknown(Instant now, UUID causation) {
        transitionTo(
                PaymentStatus.OUTCOME_UNKNOWN, "outcome_unknown", Actor.system(), now, causation);
    }

    /** One capture per payment, at most what was authorized (P7-12). */
    /**
     * The merchant captures a {@code MANUAL} payment (P7-12): one capture, {@code 0 < amount <=
     * amount_authorized}; the acquirer releases the rest of the hold. The checks are ordered from
     * "wrong payment" to "wrong amount", so each request gets the most useful error. The capture
     * method comes first: it never changes, and an AUTOMATIC payment is never AUTHORIZED when a
     * merchant could call this (it moves on to CAPTURE_PENDING at once).
     */
    public void requestCapture(long captureAmount, Actor actor, Instant now) {
        if (captureMethod != CaptureMethod.MANUAL) {
            throw new PaystreamException(
                    ErrorCode.CAPTURE_NOT_ALLOWED,
                    "This payment is captured automatically; only MANUAL payments are captured"
                            + " with this call.");
        }
        if (status != PaymentStatus.AUTHORIZED) {
            throw illegal(PaymentStatus.CAPTURE_PENDING);
        }
        if (!now.isBefore(expiresAt)) {
            throw new PaystreamException(
                    ErrorCode.PAYMENT_EXPIRED,
                    "The authorization expired at "
                            + expiresAt
                            + " and can no longer be captured.");
        }
        if (captureAmount <= 0 || captureAmount > amountAuthorized) {
            throw new PaystreamException(
                    ErrorCode.AMOUNT_EXCEEDS_CAPTURABLE,
                    "Capture amount must be between 1 and the authorized "
                            + amountAuthorized
                            + ".");
        }
        transitionTo(PaymentStatus.CAPTURE_PENDING, "capture_requested", actor, now, null);
    }

    public void capturePending(long captureAmount, Instant now, UUID causation) {
        if (captureAmount <= 0 || captureAmount > amountAuthorized) {
            throw new IllegalStateException(
                    "Capture of " + captureAmount + " exceeds the authorized " + amountAuthorized);
        }
        transitionTo(
                PaymentStatus.CAPTURE_PENDING, "capture_requested", Actor.system(), now, causation);
    }

    public void captured(
            long captureAmount, Currency captureCurrency, Instant now, UUID causation) {
        if (captureCurrency != currency || captureAmount <= 0 || captureAmount > amountAuthorized) {
            throw new IllegalStateException(
                    "Acquirer captured "
                            + captureAmount
                            + " "
                            + captureCurrency
                            + " of an authorization of "
                            + amountAuthorized
                            + " "
                            + currency);
        }
        transitionTo(PaymentStatus.CAPTURED, "captured", Actor.system(), now, causation);
        this.amountCaptured = captureAmount;
        this.capturedAt = now;
    }

    public void captureUnknown(Instant now, UUID causation) {
        transitionTo(
                PaymentStatus.CAPTURE_UNKNOWN, "capture_unknown", Actor.system(), now, causation);
    }

    /** The capture definitively did not happen: the authorization (hold) is still there. */
    public void captureFailed(String code, Instant now, UUID causation) {
        transitionTo(PaymentStatus.AUTHORIZED, "capture_failed", Actor.system(), now, causation);
        this.failureCode = Objects.requireNonNull(code, "code");
    }

    /**
     * An automatic capture failed: nobody will capture this payment, so Paystream cancels it and
     * the saga voids the hold (P7-7). Final at once, whatever the void takes (P7-6).
     */
    public void cancelAfterCaptureFailure(Instant now, UUID causation) {
        if (captureMethod != CaptureMethod.AUTOMATIC) {
            throw new IllegalStateException("Only an automatic capture is cancelled by Paystream");
        }
        transitionTo(
                PaymentStatus.CANCELLED,
                CancellationReason.CAPTURE_FAILED.apiValue(),
                Actor.system(),
                now,
                causation);
        this.cancellationReason = CancellationReason.CAPTURE_FAILED;
        this.cancelledAt = now;
    }

    // --- Phase 9: refunds (design §2.2) -------------------------------------------------------

    /**
     * The merchant asks to refund {@code requested} (null = everything still refundable). The rule
     * is <b>refunded + pending &lt;= captured</b>: a refund the bank hasn't answered yet already
     * counts, otherwise two in-flight refunds could each see the whole captured amount. The caller
     * holds the payment's row lock, so no other refund decides between this check and the commit;
     * {@code chk_pay_refunded} refuses the commit if that were ever not true.
     *
     * <p>The payment's status does not change: it changes when money moves ({@link
     * #refundSucceeded}), not when a refund is requested (P9-5).
     *
     * @return the new PENDING refund; the caller persists it in the same transaction
     */
    public Refund reserveRefund(
            Long requested, RefundReason reason, String metadataJson, Instant now) {
        if (status != PaymentStatus.CAPTURED && status != PaymentStatus.PARTIALLY_REFUNDED) {
            throw new PaystreamException(
                    ErrorCode.REFUND_NOT_ALLOWED,
                    status == PaymentStatus.REFUNDED
                            ? "This payment is already fully refunded."
                            : "Only a captured payment can be refunded; this payment is "
                                    + status
                                    + (status == PaymentStatus.AUTHORIZED
                                            ? " (cancel it to release the authorization)."
                                            : "."));
        }
        if (refundCount >= Refund.MAX_PER_PAYMENT) {
            throw new PaystreamException( // P11-4: see Refund's request numbers
                    ErrorCode.REFUND_NOT_ALLOWED,
                    "A payment can have at most " + Refund.MAX_PER_PAYMENT + " refunds.");
        }
        long available = amountRefundable().minorUnits();
        long amountToRefund = requested == null ? available : requested;
        if (amountToRefund <= 0 || amountToRefund > available) {
            throw new PaystreamException(
                    ErrorCode.REFUND_EXCEEDS_AVAILABLE,
                    available == 0
                            ? "Nothing is left to refund: refunds pending or succeeded already"
                                    + " cover the captured "
                                    + amountCaptured
                                    + "."
                            : "Refund amount must be between 1 and the "
                                    + available
                                    + " still available (captured "
                                    + amountCaptured
                                    + ", refunded "
                                    + amountRefunded
                                    + ", pending "
                                    + amountRefundPending
                                    + ").");
        }
        this.amountRefundPending += amountToRefund;
        this.refundCount += 1;
        this.updatedAt = now;
        return Refund.pending(this, refundCount, amountToRefund, reason, metadataJson, now);
    }

    /**
     * The bank refunded: the reservation becomes a refund, and the payment is {@code
     * PARTIALLY_REFUNDED}, or {@code REFUNDED} once everything captured is refunded.
     */
    public void refundSucceeded(Refund refund, Instant now, UUID causation) {
        release(refund);
        this.amountRefunded += refund.amount().minorUnits();
        transitionTo(
                amountRefunded == amountCaptured
                        ? PaymentStatus.REFUNDED
                        : PaymentStatus.PARTIALLY_REFUNDED,
                "refunded",
                Actor.system(),
                now,
                causation);
        refund.succeeded(now);
    }

    /** The refund definitively did not happen: its amount is available again. */
    public void refundFailed(Refund refund, String code, Instant now) {
        release(refund);
        this.updatedAt = now;
        refund.failed(code, now);
    }

    private void release(Refund refund) {
        if (!refund.getPaymentId().equals(getId())
                || refund.getStatus() != RefundStatus.PENDING
                || refund.amount().minorUnits() > amountRefundPending) {
            throw new IllegalStateException(
                    "Refund "
                            + refund.publicId()
                            + " ("
                            + refund.getStatus()
                            + ", "
                            + refund.amount().minorUnits()
                            + ") does not match the pending "
                            + amountRefundPending
                            + " of payment "
                            + publicId());
        }
        this.amountRefundPending -= refund.amount().minorUnits();
    }

    private void transitionTo(
            PaymentStatus target, String reason, Actor actor, Instant now, UUID causation) {
        if (!PaymentStateMachine.canTransition(status, target)) {
            throw illegal(target);
        }
        history.add(new StatusChange(this, status, target, reason, actor, now, causation));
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

    public Money amountAuthorized() {
        return Money.of(amountAuthorized, currency);
    }

    public Money amountCaptured() {
        return Money.of(amountCaptured, currency);
    }

    public Money amountRefunded() {
        return Money.of(amountRefunded, currency);
    }

    public Money amountRefundPending() {
        return Money.of(amountRefundPending, currency);
    }

    /** What a new refund may still take: captured - refunded - pending. Derived, not stored. */
    public Money amountRefundable() {
        return Money.of(amountCaptured - amountRefunded - amountRefundPending, currency);
    }

    public int getRefundCount() {
        return refundCount;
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

    public String getAuthorizationCode() {
        return authorizationCode;
    }

    public String getAcquirerReference() {
        return acquirerReference;
    }

    public Instant getAuthorizedAt() {
        return authorizedAt;
    }

    public Instant getCapturedAt() {
        return capturedAt;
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
