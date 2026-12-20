package com.paystream.payment.saga;

import com.paystream.events.authorization.AcquirerOperation;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.PostLoad;
import jakarta.persistence.PostPersist;
import jakarta.persistence.Table;
import jakarta.persistence.Transient;
import jakarta.persistence.Version;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;
import org.springframework.data.domain.Persistable;

/**
 * The mechanics of one payment's saga (design §2.2, §4.1): which step, which command a reply must
 * answer, and the one alarm clock. Changed only by {@link PaymentSaga}; the payment's status is the
 * business truth and lives on the payment.
 *
 * <p>Its id is the payment's id: one payment saga per payment.
 */
@Entity
@Table(name = "saga_instances")
public class SagaInstance implements Persistable<UUID> {

    static final String PAYMENT_SAGA = "PAYMENT";

    @Id
    @Column(name = "id", nullable = false, updatable = false)
    private UUID id;

    @Column(name = "saga_type", nullable = false, length = 24, updatable = false)
    private String sagaType;

    @Enumerated(EnumType.STRING)
    @JdbcTypeCode(SqlTypes.VARCHAR)
    @Column(name = "status", nullable = false, length = 16)
    private SagaStatus status;

    @Enumerated(EnumType.STRING)
    @JdbcTypeCode(SqlTypes.VARCHAR)
    @Column(name = "current_step", nullable = false, length = 24)
    private SagaStep step;

    @Enumerated(EnumType.STRING)
    @JdbcTypeCode(SqlTypes.VARCHAR)
    @Column(name = "inquiry_operation", length = 16)
    private AcquirerOperation inquiryOperation;

    @Column(name = "current_command_id")
    private UUID currentCommandId;

    @Column(name = "operation_key", length = 80)
    private String operationKey;

    @Column(name = "capture_attempt", nullable = false)
    private int captureAttempt;

    @Column(name = "capture_amount")
    private Long captureAmount;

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

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    @Version
    @Column(name = "version", nullable = false)
    private int version;

    @Transient private boolean isNew = true;

    protected SagaInstance() {}

    static SagaInstance forPayment(UUID paymentId, Instant now) {
        SagaInstance s = new SagaInstance();
        s.id = Objects.requireNonNull(paymentId, "paymentId");
        s.sagaType = PAYMENT_SAGA;
        s.status = SagaStatus.RUNNING;
        s.step = SagaStep.AUTHORIZE;
        s.createdAt = now;
        s.updatedAt = now;
        return s;
    }

    // --- changes, made only by PaymentSaga ---------------------------------------------------

    /** A new operation's command is sent: its reply is expected by {@code deadline}. */
    void begin(SagaStep next, String key, UUID commandId, Instant deadline, Instant now) {
        this.step = next;
        this.status = SagaStatus.RUNNING;
        this.inquiryOperation = null;
        this.operationKey = key;
        this.currentCommandId = commandId;
        this.stepAttempt = 1;
        this.nextAction = NextAction.AWAIT;
        this.nextActionAt = deadline;
        this.stuckReason = null;
        this.updatedAt = now;
    }

    /**
     * The outcome of {@code operation} is unknown: ask, first at {@code firstInquiryAt}. The
     * current command id is kept on purpose: if the original command still gets a definitive reply
     * (a rebalance can make authorization-service answer twice), it is accepted (§14.2).
     */
    void startInquiry(AcquirerOperation operation, Instant firstInquiryAt, Instant now) {
        this.step = SagaStep.INQUIRE;
        this.inquiryOperation = operation;
        this.stepAttempt = 0;
        this.inquiryNotSent = 0;
        this.nextAction = NextAction.SEND;
        this.nextActionAt = firstInquiryAt;
        this.updatedAt = now;
    }

    /** Send the step's next command at {@code at} (next inquiry, void retry). */
    void sendAt(Instant at, Instant now) {
        this.status = SagaStatus.RUNNING;
        this.nextAction = NextAction.SEND;
        this.nextActionAt = at;
        this.updatedAt = now;
    }

    /**
     * P14-11: the last inquiry never reached the bank; ask again at {@code at}. Counted so that the
     * backoff skips it and the allowance is bounded.
     */
    void inquiryNotSent(Instant at, Instant now) {
        this.inquiryNotSent++;
        sendAt(at, now);
    }

    /** The step's next command was sent. Same operation, same key: only the command id is new. */
    void resent(UUID commandId, Instant deadline, Instant now) {
        this.currentCommandId = commandId;
        this.stepAttempt++;
        this.nextAction = NextAction.AWAIT;
        this.nextActionAt = deadline;
        this.updatedAt = now;
    }

    /**
     * The try definitively did not happen (never sent, never processed): the next try is a new
     * operation at the acquirer, {@code key}, sent at {@code at}. No command is in flight until
     * then, so a late duplicate of the failed reply is stale. {@code stepAttempt} keeps counting
     * every try, for the backoff and the alert.
     */
    void retryAs(String key, Instant at, Instant now) {
        this.status = SagaStatus.RUNNING;
        this.operationKey = key;
        this.currentCommandId = null;
        this.nextAction = NextAction.SEND;
        this.nextActionAt = at;
        this.updatedAt = now;
    }

    void captureRequested(long amount) {
        this.captureAttempt++;
        this.captureAmount = amount;
    }

    void waitForMerchant(Instant now) {
        finish(SagaStep.WAITING, SagaStatus.WAITING, now);
    }

    void complete(Instant now) {
        finish(SagaStep.DONE, SagaStatus.COMPLETED, now);
    }

    /**
     * Stop acting alone. Step, operation and current command are kept: the runbook needs them, and
     * a late definitive reply to the current command is still accepted.
     */
    void stuck(String reason, Instant now) {
        this.status = SagaStatus.STUCK;
        this.stuckReason = reason;
        this.nextAction = null;
        this.nextActionAt = null;
        this.updatedAt = now;
    }

    private void finish(SagaStep next, SagaStatus nextStatus, Instant now) {
        this.step = next;
        this.status = nextStatus;
        this.inquiryOperation = null;
        this.operationKey = null;
        this.currentCommandId = null;
        this.stepAttempt = 0;
        this.nextAction = null;
        this.nextActionAt = null;
        this.stuckReason = null;
        this.updatedAt = now;
    }

    // --- reads ---------------------------------------------------------------------------------

    @Override
    public UUID getId() {
        return id;
    }

    @Override
    public boolean isNew() {
        return isNew;
    }

    @PostLoad
    @PostPersist
    void markNotNew() {
        this.isNew = false;
    }

    public SagaStatus status() {
        return status;
    }

    public SagaStep step() {
        return step;
    }

    public AcquirerOperation inquiryOperation() {
        return inquiryOperation;
    }

    public UUID currentCommandId() {
        return currentCommandId;
    }

    public String operationKey() {
        return operationKey;
    }

    public int captureAttempt() {
        return captureAttempt;
    }

    public Long captureAmount() {
        return captureAmount;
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

    /** When the merchant confirmed (the saga starts in the confirm transaction). */
    public Instant createdAt() {
        return createdAt;
    }

    public Instant nextActionAt() {
        return nextActionAt;
    }

    public String stuckReason() {
        return stuckReason;
    }

    public int version() {
        return version;
    }

    @Override
    public boolean equals(Object o) {
        return this == o || (o instanceof SagaInstance other && id.equals(other.id));
    }

    @Override
    public int hashCode() {
        return id.hashCode();
    }
}
