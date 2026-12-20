package com.paystream.payment.domain;

import com.paystream.common.id.IdPrefix;
import com.paystream.common.id.PublicIds;
import com.paystream.payment.saga.NextAction;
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
 * <payment>:refund:<sequence>} (P9-4). A refund the bank refused or didn't process is never
 * retried; the merchant creates a new refund.
 *
 * <p>Phase 11 (P11-4): a refund the bank never <em>received</em> (the connection was refused) is
 * sent again with a new request id, because one request id names one POST for life (7b). The try is
 * part of the number: {@code n = (try - 1) * 1000 + sequence}, so {@code refund:1} then {@code
 * refund:1001}, {@code refund:2001}. Every try's id still leads back to its refund ({@link
 * #sequenceOf}), which is why a payment has at most {@link #MAX_PER_PAYMENT} refunds.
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

    // --- processing at the bank (9b, design §2.3): changed only by RefundProcess ----------------

    /** Null once the refund ended (chk_refund_step). */
    @Enumerated(EnumType.STRING)
    @JdbcTypeCode(SqlTypes.VARCHAR)
    @Column(name = "step", length = 16)
    private RefundStep step;

    @Column(name = "current_command_id")
    private UUID currentCommandId;

    @Column(name = "step_attempt", nullable = false)
    private int stepAttempt;

    @Column(name = "inquiry_not_sent", nullable = false)
    private int inquiryNotSent;

    @Enumerated(EnumType.STRING)
    @JdbcTypeCode(SqlTypes.VARCHAR)
    @Column(name = "next_action", length = 8)
    private NextAction nextAction;

    @Column(name = "next_action_at")
    private Instant nextActionAt;

    @Column(name = "stuck_reason", length = 64)
    private String stuckReason;

    @Column(name = "acquirer_reference", length = 64)
    private String acquirerReference;

    @Enumerated(EnumType.STRING)
    @JdbcTypeCode(SqlTypes.VARCHAR)
    @Column(name = "resolved_via", length = 16)
    private ResolvedVia resolvedVia;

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

    /** Refunds per payment: the sequence must fit in the request number's last three digits. */
    public static final int MAX_PER_PAYMENT = 999;

    private static final int TRY_STEP = 1000;

    @Column(name = "request_try", nullable = false)
    private int requestTry = 1;

    protected Refund() {}

    /** The refund's sequence, from the number of any of its tries' request ids. */
    public static int sequenceOf(int requestNumber) {
        return requestNumber % TRY_STEP;
    }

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
        r.step = RefundStep.REFUND; // sent in the same transaction (RefundProcess#start)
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
        this.step = null;
        this.currentCommandId = null;
        this.nextAction = null;
        this.nextActionAt = null;
        this.stuckReason = null;
    }

    // --- processing changes, made only by RefundProcess ----------------------------------------

    /** The refund command was sent: its reply is expected by {@code deadline}. */
    public void sent(UUID commandId, Instant deadline, Instant now) {
        requirePending("be sent");
        this.step = RefundStep.REFUND;
        this.currentCommandId = Objects.requireNonNull(commandId, "commandId");
        this.stepAttempt = 1;
        this.nextAction = NextAction.AWAIT;
        this.nextActionAt = deadline;
        this.updatedAt = now;
    }

    /**
     * The bank's answer is unknown: ask, first at {@code firstInquiryAt}. The current command id is
     * kept: a late definitive answer to the refund command itself is still accepted (as the saga
     * does, phase-07 §14.2).
     */
    public void startInquiry(Instant firstInquiryAt, Instant now) {
        requirePending("be inquired about");
        this.step = RefundStep.INQUIRE;
        this.stepAttempt = 0;
        this.inquiryNotSent = 0;
        sendAt(firstInquiryAt, now);
    }

    /** Send the next inquiry at {@code at}. */
    public void sendAt(Instant at, Instant now) {
        requirePending("send");
        this.nextAction = NextAction.SEND;
        this.nextActionAt = Objects.requireNonNull(at, "at");
        this.updatedAt = now;
    }

    /** P14-11: the last inquiry never reached the bank; ask again at {@code at}, budget intact. */
    public void inquiryNotSent(Instant at, Instant now) {
        if (step != RefundStep.INQUIRE) {
            throw new IllegalStateException("Refund " + publicId() + " is not inquiring");
        }
        this.inquiryNotSent++;
        sendAt(at, now);
    }

    /** An inquiry was sent: only the command id is new; the bank request id never changes. */
    public void inquirySent(UUID commandId, Instant deadline, Instant now) {
        if (step != RefundStep.INQUIRE) {
            throw new IllegalStateException("Refund " + publicId() + " is not inquiring");
        }
        this.currentCommandId = Objects.requireNonNull(commandId, "commandId");
        this.stepAttempt++;
        this.nextAction = NextAction.AWAIT;
        this.nextActionAt = deadline;
        this.updatedAt = now;
    }

    /**
     * P11-4: the bank never received this try. The next try, with the next request number, is sent
     * at {@code at}; no command is in flight until then, so a late duplicate of the failed reply is
     * stale.
     */
    public void retryAt(Instant at, Instant now) {
        requirePending("be retried");
        if (step != RefundStep.REFUND) {
            throw new IllegalStateException("Refund " + publicId() + " is not being sent");
        }
        this.requestTry++;
        this.currentCommandId = null;
        sendAt(at, now);
    }

    /**
     * Stop acting alone. The current command is kept: a late definitive answer to it is still
     * accepted.
     */
    public void stuck(String reason, Instant now) {
        requirePending("be stuck");
        this.step = RefundStep.STUCK;
        this.stuckReason = Objects.requireNonNull(reason, "reason");
        this.nextAction = null;
        this.nextActionAt = null;
        this.updatedAt = now;
    }

    /**
     * How the outcome became known, recorded after {@link Payment#refundSucceeded} or {@link
     * Payment#refundFailed}.
     *
     * @param via null when a newer producer used a word this build doesn't know
     * @param reference the bank's reference of a successful refund; null otherwise
     */
    public void resolved(ResolvedVia via, String reference) {
        if (status == RefundStatus.PENDING) {
            throw new IllegalStateException("Refund " + publicId() + " has not ended");
        }
        this.resolvedVia = via;
        this.acquirerReference = reference;
    }

    private void requirePending(String what) {
        if (status != RefundStatus.PENDING) {
            throw new IllegalStateException(
                    "Refund " + publicId() + " is " + status + " and can't " + what);
        }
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

    /** Which try this is (1 = the first request); see the class comment. */
    public int requestTry() {
        return requestTry;
    }

    /** n in {@code <payment>:refund:<n>} of the current try. */
    public int requestNumber() {
        return (requestTry - 1) * TRY_STEP + sequence;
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

    public RefundStep step() {
        return step;
    }

    public UUID currentCommandId() {
        return currentCommandId;
    }

    public int inquiryNotSent() {
        return inquiryNotSent;
    }

    public int stepAttempt() {
        return stepAttempt;
    }

    public NextAction nextAction() {
        return nextAction;
    }

    public Instant nextActionAt() {
        return nextActionAt;
    }

    public String stuckReason() {
        return stuckReason;
    }

    public String getAcquirerReference() {
        return acquirerReference;
    }

    public ResolvedVia resolvedVia() {
        return resolvedVia;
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
