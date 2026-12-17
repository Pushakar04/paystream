package com.paystream.payment.saga;

import com.paystream.common.id.IdPrefix;
import com.paystream.common.id.PublicIds;
import com.paystream.events.EventEnvelope;
import com.paystream.events.EventPayload;
import com.paystream.inbox.Inbox;
import com.paystream.outbox.OutboxWriter;
import com.paystream.payment.application.events.Commands;
import com.paystream.payment.application.events.PaymentEvents;
import com.paystream.payment.domain.Payment;
import com.paystream.payment.domain.PaymentStatus;
import com.paystream.payment.infrastructure.PaymentRepository;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Loads, decides ({@link PaymentSaga}), saves. Every reply and every alarm is <b>one
 * transaction</b> (design §2.2): inbox record → payment transitions, each with its history row and
 * {@code payment.*} event → saga change → next command in the outbox. All or nothing: a crash
 * anywhere redelivers the reply, and the inbox has no record of it yet.
 *
 * <p>Lock order: the payment's UPDATE runs first (flushed per transition), the saga's at commit
 * (design §4.1: payments, then saga_instances).
 */
public class SagaService {

    /** The reply consumer's group, also the inbox's key (design §5.2). */
    public static final String GROUP = "payment-service-saga";

    /**
     * The resolution consumer's group, also its inbox key (Phase 9 §2.11): its own, so a
     * resolution's event id never collides with a reply's in the inbox, and its lag is its own.
     */
    public static final String RESOLUTIONS_GROUP = "payment-service-resolutions";

    private static final Logger log = LoggerFactory.getLogger(SagaService.class);

    static final Duration POISON_DELAY = Duration.ofMinutes(1);

    private final PaymentRepository payments;
    private final SagaRepository sagas;
    private final PaymentSaga saga;
    private final OutboxWriter outbox;
    private final Inbox inbox;
    private final TransactionTemplate tx;
    private final Clock clock;
    private final MeterRegistry meters;

    public SagaService(
            PaymentRepository payments,
            SagaRepository sagas,
            PaymentSaga saga,
            OutboxWriter outbox,
            Inbox inbox,
            TransactionTemplate tx,
            Clock clock,
            MeterRegistry meters) {
        this.payments = payments;
        this.sagas = sagas;
        this.saga = saga;
        this.outbox = outbox;
        this.inbox = inbox;
        this.tx = tx;
        this.clock = clock;
        this.meters = meters;
    }

    /**
     * The merchant confirmed: start the saga and send AuthorizePayment. Runs in the caller's
     * transaction, the one that moved the payment to AUTHORIZATION_PENDING (flushed already).
     */
    public void start(Payment p, Instant now, String correlationId) {
        PaymentSaga.Start started = saga.start(p, now);
        sagas.save(started.saga());
        outbox.append(Commands.envelope(started.command(), p, now, correlationId, null));
        meters.counter("paystream.saga.commands", "type", "authorize").increment();
    }

    /**
     * The merchant captured a MANUAL payment (already CAPTURE_PENDING and flushed): send the
     * capture. Runs in the caller's transaction, like {@link #start}.
     */
    public void capture(Payment p, long amount, Instant now, String correlationId) {
        SagaInstance s = sagaOf(p);
        SagaCommand command = saga.capture(p, s, amount, now);
        sagas.saveAndFlush(s);
        send(command, p, now, correlationId, null);
    }

    /**
     * The payment was cancelled or expired while AUTHORIZED (already flushed): void the hold. Runs
     * in the caller's transaction, so the final status and the void commit together (P7-6).
     *
     * @param correlationId the merchant's request, or null for the expiry sweeper
     */
    public void releaseHold(Payment p, Instant now, String correlationId) {
        SagaInstance s = sagaOf(p);
        SagaCommand command = saga.releaseHold(p, s, now);
        sagas.saveAndFlush(s);
        send(command, p, now, correlationId, null);
    }

    private SagaInstance sagaOf(Payment p) {
        return sagas.findById(p.getId())
                .orElseThrow(() ->
                        new IllegalStateException(
                                "Authorized payment " + p.publicId() + " has no saga"));
    }

    /** One reply from authorization-service, one transaction. */
    /**
     * A resolution from the acquirer's files about a payment operation, one transaction (Phase 9
     * §2.11). {@code answer} is the reply it stands for ({@code Resolutions.answer}).
     */
    public void onResolution(EventEnvelope resolution, EventPayload answer) {
        tx.executeWithoutResult(status -> {
            if (!inbox.firstTime(RESOLUTIONS_GROUP, resolution.eventId())) {
                meters.counter("paystream.saga.resolutions", "verdict", "duplicate").increment();
                return;
            }
            UUID paymentId = PublicIds.decode(IdPrefix.PAYMENT, resolution.aggregateId());
            Payment p =
                    payments.findById(paymentId)
                            .orElseThrow(() ->
                                    new SagaViolationException(
                                            "Resolution for unknown payment "
                                                    + resolution.aggregateId()));
            SagaInstance s =
                    sagas.findById(paymentId)
                            .orElseThrow(() ->
                                    new SagaViolationException(
                                            "Resolution for payment "
                                                    + resolution.aggregateId()
                                                    + " that has no saga"));
            Instant now = clock.instant();
            Decision d = saga.onResolution(p, s, answer, now);
            meters.counter(
                            "paystream.saga.resolutions",
                            "verdict",
                            d.verdict().name().toLowerCase(java.util.Locale.ROOT))
                    .increment();
            switch (d.verdict()) {
                case STALE ->
                        log.info(
                                "Stale resolution {} ({}) for {}: the saga no longer waits for it",
                                resolution.eventId(),
                                answer.getClass().getSimpleName(),
                                resolution.aggregateId());
                case DISCREPANCY -> {
                    meters.counter(
                                    "paystream.saga.discrepancy",
                                    "kind",
                                    d.discrepancy().name().toLowerCase(java.util.Locale.ROOT))
                            .increment();
                    log.error(
                            "Discrepancy {} from the acquirer's file: {} for {} which is {}{}",
                            d.discrepancy(),
                            answer.getClass().getSimpleName(),
                            resolution.aggregateId(),
                            p.getStatus(),
                            d.command() != null ? ": voiding the hold" : ": needs a person");
                    apply(p, s, d, now, resolution.correlationId(), resolution.eventId());
                }
                default -> {
                    log.info(
                            "Resolved {} for {} from the acquirer's file",
                            answer.getClass().getSimpleName(),
                            resolution.aggregateId());
                    apply(p, s, d, now, resolution.correlationId(), resolution.eventId());
                }
            }
        });
    }

    public void onReply(EventEnvelope reply) {
        tx.executeWithoutResult(status -> {
            if (!inbox.firstTime(GROUP, reply.eventId())) {
                meters.counter("paystream.saga.replies.duplicate").increment();
                return;
            }
            UUID paymentId = PublicIds.decode(IdPrefix.PAYMENT, reply.aggregateId());
            Payment p =
                    payments.findById(paymentId)
                            .orElseThrow(() ->
                                    new SagaViolationException(
                                            "Reply for unknown payment " + reply.aggregateId()));
            SagaInstance s =
                    sagas.findById(paymentId)
                            .orElseThrow(() ->
                                    new SagaViolationException(
                                            "Reply for payment "
                                                    + reply.aggregateId()
                                                    + " that has no saga"));
            Instant now = clock.instant();
            SagaStep before = s.step();
            Decision d = saga.onReply(p, s, reply, now);
            if (d.verdict() == Decision.Verdict.DISCREPANCY) {
                meters.counter(
                                "paystream.saga.discrepancy",
                                "kind",
                                d.discrepancy().name().toLowerCase(java.util.Locale.ROOT))
                        .increment();
                log.error( // §2.11: alerted (Phase 18); a person checks every one
                        "Discrepancy {}: {} ({}) for {} which is {}{}",
                        d.discrepancy(),
                        reply.eventId(),
                        reply.eventType(),
                        reply.aggregateId(),
                        p.getStatus(),
                        d.command() != null ? ": voiding the hold" : ": needs a person");
                apply(p, s, d, now, reply.correlationId(), reply.eventId());
                return;
            }
            if (d.verdict() == Decision.Verdict.STALE) {
                meters.counter("paystream.saga.replies.stale").increment();
                log.info(
                        "Stale reply {} ({}) for {}: saga waits for another command",
                        reply.eventId(),
                        reply.eventType(),
                        reply.aggregateId());
                return;
            }
            apply(p, s, d, now, reply.correlationId(), reply.eventId());
            meters.counter(
                            "paystream.saga.transitions",
                            "from",
                            before.name(),
                            "to",
                            s.step().name(),
                            "reply",
                            reply.eventType())
                    .increment();
        });
    }

    /**
     * Acts on at most one due saga (next inquiry, void retry), in its own transaction.
     *
     * <p>A saga that fails for any reason but a concurrent change is pushed back by {@link
     * #POISON_DELAY} and counted: otherwise, being the most overdue, it would be claimed first on
     * every run and block all the others.
     *
     * @return false when nothing was due
     */
    boolean actOnOneDue(Instant now) {
        AtomicReference<UUID> claimed = new AtomicReference<>();
        try {
            Boolean acted =
                    tx.execute(status -> {
                        SagaInstance s = sagas.claimDue(now).orElse(null);
                        if (s == null) {
                            return false;
                        }
                        claimed.set(s.getId());
                        Payment p = payments.findById(s.getId()).orElseThrow();
                        Decision d = saga.onDue(p, s, now);
                        sagas.saveAndFlush(s); // versioned: a reply handled meanwhile wins
                        send(d.command(), p, now, null, null);
                        if (d.command() instanceof SagaCommand.Capture) {
                            // P11-4: only a never-received capture is sent by the alarm
                            meters.counter("paystream.saga.capture_retries").increment();
                        }
                        if (s.step() == SagaStep.VOID && s.stepAttempt() > 4) {
                            log.warn( // P7-6: never give up, but people must know (Phase 18 alert)
                                    "Void of {} still not confirmed after {} attempts",
                                    p.publicId(),
                                    s.stepAttempt() - 1);
                        }
                        return true;
                    });
            return Boolean.TRUE.equals(acted);
        } catch (OptimisticLockingFailureException e) {
            throw e;
        } catch (RuntimeException e) {
            if (claimed.get() == null) {
                throw e;
            }
            log.error(
                    "Saga {} failed in the scheduler; retried in {}",
                    claimed.get(),
                    POISON_DELAY,
                    e);
            meters.counter("paystream.saga.scheduler.failures").increment();
            tx.executeWithoutResult(status ->
                    sagas.findById(claimed.get())
                            .ifPresent(s -> s.sendAt(now.plus(POISON_DELAY), now)));
            return true;
        }
    }

    private void apply(
            Payment p,
            SagaInstance s,
            Decision d,
            Instant now,
            String correlationId,
            String causationEventId) {
        UUID causation = PublicIds.decode(IdPrefix.EVENT, causationEventId);
        for (PaymentChange change : d.changes()) {
            PaymentStatus previous = p.getStatus();
            PaymentChange.applyTo(p, change, now, saga.authorizationValidity(), causation);
            // The versioned UPDATE now: a concurrent change fails here (retried), and each event
            // carries its own aggregate_version, even with two transitions in one transaction.
            payments.flush();
            outbox.append(event(change, p, previous, correlationId, causationEventId));
            meters.counter("paystream.payments.transitions", "to", p.getStatus().name())
                    .increment();
            if (change instanceof PaymentChange.Authorized
                    || change instanceof PaymentChange.Declined
                    || change instanceof PaymentChange.Failed) {
                // §2.11: reported, not alerted; a functional timing, not a benchmark (Phase 15)
                meters.timer(
                                "paystream.payment.confirm_to_terminal",
                                "outcome",
                                p.getStatus().name())
                        .record(Duration.between(s.createdAt(), now));
            }
        }
        sagas.saveAndFlush(s);
        if (d.command() != null) {
            send(d.command(), p, now, correlationId, causationEventId);
        }
    }

    private void send(
            SagaCommand command, Payment p, Instant now, String correlationId, String causation) {
        outbox.append(Commands.envelope(command, p, now, correlationId, causation));
        meters.counter("paystream.saga.commands", "type", type(command)).increment();
    }

    private static EventEnvelope event(
            PaymentChange change,
            Payment p,
            PaymentStatus previous,
            String correlationId,
            String causation) {
        return switch (change) {
            case PaymentChange.Authorized a ->
                    PaymentEvents.authorized(p, correlationId, causation);
            case PaymentChange.Declined c -> PaymentEvents.declined(p, correlationId, causation);
            case PaymentChange.Failed c -> PaymentEvents.failed(p, correlationId, causation);
            case PaymentChange.OutcomeUnknown u ->
                    PaymentEvents.outcomeUnknown(p, correlationId, causation);
            case PaymentChange.CapturePending c ->
                    PaymentEvents.capturePending(p, c.amount(), correlationId, causation);
            case PaymentChange.Captured c -> PaymentEvents.captured(p, correlationId, causation);
            case PaymentChange.CaptureUnknown c ->
                    PaymentEvents.captureUnknown(p, c.amount(), correlationId, causation);
            case PaymentChange.CaptureFailed c ->
                    PaymentEvents.captureFailed(p, c.amount(), c.code(), correlationId, causation);
            case PaymentChange.CancelledAfterCaptureFailure c ->
                    PaymentEvents.cancelled(p, previous, correlationId, causation);
        };
    }

    private static String type(SagaCommand command) {
        return switch (command) {
            case SagaCommand.Authorize a -> "authorize";
            case SagaCommand.Capture c -> "capture";
            case SagaCommand.Void v -> "void";
            case SagaCommand.Inquire i -> "inquire";
        };
    }
}
