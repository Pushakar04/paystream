package com.paystream.authorization.application;

import com.paystream.authorization.acquirer.AcquirerClient;
import com.paystream.authorization.acquirer.AcquirerOutcome;
import com.paystream.authorization.acquirer.AcquirerProperties;
import com.paystream.events.EventEnvelope;
import com.paystream.events.authorization.AcquirerOperation;
import com.paystream.events.authorization.AuthorizePaymentV1;
import com.paystream.events.authorization.CapturePaymentV1;
import com.paystream.events.authorization.InquireStatusV1;
import com.paystream.events.authorization.OperationFailureCode;
import com.paystream.events.authorization.RefundPaymentV1;
import com.paystream.events.authorization.UnknownOutcomeReason;
import com.paystream.events.authorization.Via;
import com.paystream.events.authorization.VoidAuthorizationV1;
import com.paystream.outbox.OutboxWriter;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.Optional;
import java.util.function.Supplier;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * One command → at most one POST to the acquirer, ever (design §2.5, §4.2).
 *
 * <pre>
 * TX1   INSERT attempt PENDING              (unique acquirer_request_id)
 *       ── no transaction open ──  HTTP to the acquirer (≤ connect + read timeout)
 * TX2   lock row, record outcome, append the reply to the outbox
 * </pre>
 *
 * <p>If TX1 finds the row already there (a redelivered command, or a crash between TX1 and TX2):
 *
 * <ul>
 *   <li>final status → reply again from the row (a duplicate reply is harmless, §2.8);
 *   <li>PENDING or UNKNOWN → <b>inquire</b> ({@code GET /status}), never POST again.
 * </ul>
 *
 * <p>The HTTP call is outside any transaction so a slow bank never holds a database connection or
 * row lock for seconds.
 */
public class AttemptService {

    private final AttemptRepository attempts;
    private final AcquirerClient acquirer;
    private final AcquirerProperties properties;
    private final OutboxWriter outbox;
    private final Replies replies;
    private final TransactionTemplate tx;
    private final MeterRegistry meters;

    public AttemptService(
            AttemptRepository attempts,
            AcquirerClient acquirer,
            AcquirerProperties properties,
            OutboxWriter outbox,
            Replies replies,
            TransactionTemplate tx,
            MeterRegistry meters) {
        this.attempts = attempts;
        this.acquirer = acquirer;
        this.properties = properties;
        this.outbox = outbox;
        this.replies = replies;
        this.tx = tx;
        this.meters = meters;
    }

    public void authorize(EventEnvelope command, AuthorizePaymentV1 c) {
        execute(
                command,
                new NewAttempt(
                        c.acquirerRequestId(),
                        c.paymentId(),
                        command.merchantId(),
                        AcquirerOperation.AUTHORIZE,
                        c.amount(),
                        c.currency()),
                () ->
                        acquirer.authorize(
                                c.acquirerRequestId(),
                                c.amount(),
                                c.currency(),
                                c.paymentMethod().token()));
    }

    public void capture(EventEnvelope command, CapturePaymentV1 c) {
        execute(
                command,
                new NewAttempt(
                        c.acquirerRequestId(),
                        c.paymentId(),
                        command.merchantId(),
                        AcquirerOperation.CAPTURE,
                        c.amount(),
                        c.currency()),
                () ->
                        acquirer.capture(
                                c.acquirerRequestId(),
                                c.authorizationRequestId(),
                                c.amount(),
                                c.currency()));
    }

    public void voidAuthorization(EventEnvelope command, VoidAuthorizationV1 c) {
        execute(
                command,
                new NewAttempt(
                        c.acquirerRequestId(),
                        c.paymentId(),
                        command.merchantId(),
                        AcquirerOperation.VOID,
                        null,
                        null),
                () ->
                        acquirer.voidAuthorization(
                                c.acquirerRequestId(), c.authorizationRequestId()));
    }

    /** Phase 9b: like a capture, one POST per request id, ever; a redelivery inquires. */
    public void refund(EventEnvelope command, RefundPaymentV1 c) {
        execute(
                command,
                new NewAttempt(
                        c.acquirerRequestId(),
                        c.paymentId(),
                        command.merchantId(),
                        AcquirerOperation.REFUND,
                        c.amount(),
                        c.currency()),
                () ->
                        acquirer.refund(
                                c.acquirerRequestId(),
                                c.captureRequestId(),
                                c.amount(),
                                c.currency()));
    }

    public void inquire(EventEnvelope command, InquireStatusV1 c) {
        Optional<Attempt> attempt = tx.execute(s -> attempts.find(c.acquirerRequestId()));
        if (attempt.isEmpty()) {
            count(command, "never_sent");
            tx.executeWithoutResult(s ->
                    outbox.append(
                            replies.neverSent(command, c.operation(), c.acquirerRequestId())));
            return;
        }
        if (attempt.get().operation() != c.operation()) {
            throw new RejectedCommandException(
                    "inquiry for "
                            + c.operation()
                            + " but "
                            + c.acquirerRequestId()
                            + " is "
                            + attempt.get().operation());
        }
        answerExisting(command, attempt.get());
    }

    private void execute(
            EventEnvelope command, NewAttempt attempt, Supplier<AcquirerOutcome> post) {
        boolean first = Boolean.TRUE.equals(tx.execute(s -> attempts.insertPending(attempt)));
        if (first) {
            count(command, "sent");
            finish(command, attempt.acquirerRequestId(), post.get(), Via.REQUEST);
            return;
        }
        Attempt existing =
                tx.execute(s -> attempts.find(attempt.acquirerRequestId())).orElseThrow();
        if (!existing.sameRequestAs(attempt)) {
            throw new RejectedCommandException(
                    attempt.acquirerRequestId() + " already names a different operation or amount");
        }
        answerExisting(command, existing);
    }

    /** A row exists: reply from it if final, otherwise inquire. Never POST. */
    private void answerExisting(EventEnvelope command, Attempt existing) {
        if (existing.status().isFinal()) {
            count(command, "re_reply");
            tx.executeWithoutResult(s -> outbox.append(replies.to(command, existing)));
            return;
        }
        count(command, "inquiry");
        AcquirerOutcome outcome =
                acquirer.status(existing.operation(), existing.acquirerRequestId());
        finish(command, existing.acquirerRequestId(), outcome, Via.INQUIRY);
    }

    /** TX2. A row that became final meanwhile (another instance) is not overwritten. */
    private void finish(
            EventEnvelope command, String acquirerRequestId, AcquirerOutcome outcome, Via via) {
        tx.executeWithoutResult(s -> {
            Attempt current = attempts.findForUpdate(acquirerRequestId).orElseThrow();
            if (!current.status().isFinal()) {
                attempts.recordOutcome(acquirerRequestId, resolveNotFound(outcome, current), via);
                current = attempts.find(acquirerRequestId).orElseThrow();
            }
            outbox.append(replies.to(command, current));
        });
    }

    /**
     * §2.5: NOT_FOUND right after a timeout may only mean "still queued inside the bank". Only a
     * request older than {@code not-found-after} is concluded "not processed".
     */
    private AcquirerOutcome resolveNotFound(AcquirerOutcome outcome, Attempt attempt) {
        if (!(outcome instanceof AcquirerOutcome.NotFound)) {
            return outcome;
        }
        return attempt.age().compareTo(properties.notFoundAfter()) >= 0
                ? new AcquirerOutcome.Failed(OperationFailureCode.NOT_PROCESSED)
                : new AcquirerOutcome.Unknown(UnknownOutcomeReason.NOT_FOUND_YET);
    }

    private void count(EventEnvelope command, String path) {
        meters.counter(
                        "paystream.authorization.commands",
                        "type",
                        command.eventType(),
                        "path",
                        path)
                .increment();
    }
}
