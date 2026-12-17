package com.paystream.payment.refund;

import com.paystream.common.id.IdPrefix;
import com.paystream.common.id.PublicIds;
import com.paystream.events.EventEnvelope;
import com.paystream.events.authorization.AcquirerOperation;
import com.paystream.events.authorization.AcquirerRequestIds;
import com.paystream.events.authorization.RefundPaymentV1;
import com.paystream.events.reconciliation.OutcomeResolvedV1;
import com.paystream.inbox.Inbox;
import com.paystream.outbox.OutboxWriter;
import com.paystream.payment.application.events.Commands;
import com.paystream.payment.application.events.PaymentEvents;
import com.paystream.payment.domain.Payment;
import com.paystream.payment.domain.Refund;
import com.paystream.payment.infrastructure.PaymentRepository;
import com.paystream.payment.infrastructure.RefundRepository;
import com.paystream.payment.refund.RefundProcess.Decision;
import com.paystream.payment.refund.RefundProcess.Failed;
import com.paystream.payment.refund.RefundProcess.Succeeded;
import com.paystream.payment.saga.SagaInstance;
import com.paystream.payment.saga.SagaRepository;
import com.paystream.payment.saga.SagaService;
import com.paystream.payment.saga.SagaViolationException;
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
 * Loads, decides ({@link RefundProcess}), saves: the refund side of {@link SagaService} (design
 * §2.3). Every reply is one transaction: inbox record, payment and refund change, {@code refund.*}
 * event. Same inbox group as the saga: one reply consumer, dispatched by operation.
 *
 * <p>Lock order: payment ({@code FOR UPDATE}), then refund ({@code FOR UPDATE}), as in {@code
 * RefundService#create}. The scheduler locks only the refund and changes only the refund, so it
 * can't close a cycle.
 */
public class RefundProcessor {

    private static final Logger log = LoggerFactory.getLogger(RefundProcessor.class);

    static final Duration POISON_DELAY = Duration.ofMinutes(1);

    private final PaymentRepository payments;
    private final RefundRepository refunds;
    private final SagaRepository sagas;
    private final RefundProcess process;
    private final OutboxWriter outbox;
    private final Inbox inbox;
    private final TransactionTemplate tx;
    private final Clock clock;
    private final MeterRegistry meters;

    public RefundProcessor(
            PaymentRepository payments,
            RefundRepository refunds,
            SagaRepository sagas,
            RefundProcess process,
            OutboxWriter outbox,
            Inbox inbox,
            TransactionTemplate tx,
            Clock clock,
            MeterRegistry meters) {
        this.payments = payments;
        this.refunds = refunds;
        this.sagas = sagas;
        this.process = process;
        this.outbox = outbox;
        this.inbox = inbox;
        this.tx = tx;
        this.clock = clock;
        this.meters = meters;
    }

    /**
     * A refund was just reserved (caller's transaction, payment locked and flushed, refund saved):
     * send it to the bank. It names the payment's successful capture, the last one the saga sent.
     */
    public void start(Payment p, Refund r, Instant now, String correlationId) {
        RefundProcess.Command command = process.start(p, r, captureRequestId(p), now);
        send(command, p, now, correlationId, null, "refund");
    }

    /** The payment's successful capture: the last one the saga sent. */
    private String captureRequestId(Payment p) {
        SagaInstance saga =
                sagas.findById(p.getId())
                        .orElseThrow(() ->
                                new IllegalStateException(
                                        "Captured payment " + p.publicId() + " has no saga"));
        return AcquirerRequestIds.of(
                p.publicId(), AcquirerOperation.CAPTURE, saga.captureAttempt());
    }

    /** One refund reply from authorization-service, one transaction. */
    public void onReply(EventEnvelope reply) {
        tx.executeWithoutResult(status -> {
            if (!inbox.firstTime(SagaService.GROUP, reply.eventId())) {
                meters.counter("paystream.saga.replies.duplicate").increment();
                return;
            }
            UUID paymentId = PublicIds.decode(IdPrefix.PAYMENT, reply.aggregateId());
            Payment p =
                    payments.findByIdForUpdate(paymentId)
                            .orElseThrow(() ->
                                    new SagaViolationException(
                                            "Refund reply for unknown payment "
                                                    + reply.aggregateId()));
            String requestId = RefundProcess.requestIdOf(reply.data());
            Refund r =
                    refunds.findForUpdate(paymentId, RefundProcess.sequenceOf(requestId))
                            .orElseThrow(() ->
                                    new SagaViolationException(
                                            "Reply for unknown refund " + requestId));
            Instant now = clock.instant();
            Decision d = process.onReply(p.publicId(), r, reply, now);
            switch (d.verdict()) {
                case STALE -> {
                    meters.counter("paystream.refunds.replies.stale").increment();
                    log.info(
                            "Stale reply {} ({}) for refund {}",
                            reply.eventId(),
                            reply.eventType(),
                            r.publicId());
                }
                case LATE_SUCCESS -> {
                    meters.counter("paystream.refunds.discrepancy", "kind", "late_refund")
                            .increment();
                    log.error( // the payer got money back that we told the merchant didn't move
                            "Discrepancy LATE_REFUND: {} says refund {} ({}) succeeded, but it is"
                                    + " FAILED: needs a person",
                            reply.eventId(),
                            r.publicId(),
                            requestId);
                }
                case APPLIED -> apply(p, r, d, requestId, now, reply);
            }
        });
    }

    /** A resolution from the acquirer's files about a refund, one transaction (§6.3). */
    public void onResolution(EventEnvelope resolution) {
        OutcomeResolvedV1 res = (OutcomeResolvedV1) resolution.data();
        tx.executeWithoutResult(status -> {
            if (!inbox.firstTime(SagaService.RESOLUTIONS_GROUP, resolution.eventId())) {
                meters.counter("paystream.refunds.resolutions", "verdict", "duplicate").increment();
                return;
            }
            UUID paymentId = PublicIds.decode(IdPrefix.PAYMENT, resolution.aggregateId());
            Payment p =
                    payments.findByIdForUpdate(paymentId)
                            .orElseThrow(() ->
                                    new SagaViolationException(
                                            "Resolution for unknown payment "
                                                    + resolution.aggregateId()));
            String requestId = res.acquirerRequestId();
            Refund r =
                    refunds.findForUpdate(paymentId, RefundProcess.sequenceOf(requestId))
                            .orElseThrow(() ->
                                    new SagaViolationException(
                                            "Resolution for unknown refund " + requestId));
            Instant now = clock.instant();
            Decision d = process.onResolution(p.publicId(), r, res, now);
            meters.counter(
                            "paystream.refunds.resolutions",
                            "verdict",
                            d.verdict().name().toLowerCase(java.util.Locale.ROOT))
                    .increment();
            switch (d.verdict()) {
                case STALE ->
                        log.info(
                                "Stale resolution {} for refund {}: it is {}",
                                resolution.eventId(),
                                r.publicId(),
                                r.getStatus());
                case LATE_SUCCESS -> {
                    meters.counter("paystream.refunds.discrepancy", "kind", "late_refund")
                            .increment();
                    log.error(
                            "Discrepancy LATE_REFUND: the acquirer's file says refund {} ({})"
                                    + " succeeded, but it is FAILED: needs a person",
                            r.publicId(),
                            requestId);
                }
                case APPLIED -> {
                    log.info(
                            "Refund {} ({}) resolved {} from the acquirer's file of {}",
                            r.publicId(),
                            requestId,
                            res.outcome(),
                            res.businessDate());
                    apply(p, r, d, requestId, now, resolution);
                }
            }
        });
    }

    private void apply(
            Payment p, Refund r, Decision d, String requestId, Instant now, EventEnvelope reply) {
        switch (d.outcome()) {
            case null -> {
                // still going: an inquiry was scheduled, or the refund is STUCK now
                refunds.saveAndFlush(r);
                if (r.stuckReason() != null) {
                    log.warn( // §9 F9-d: reconciliation (9d) or a person ends it
                            "Refund {} ({}) is STUCK: {}",
                            r.publicId(),
                            requestId,
                            r.stuckReason());
                }
                return;
            }
            case Succeeded s -> {
                p.refundSucceeded(r, now, PublicIds.decode(IdPrefix.EVENT, reply.eventId()));
                r.resolved(s.via(), s.acquirerReference());
                payments.flush();
                outbox.append(
                        PaymentEvents.refundSucceeded(
                                p, r, requestId, reply.correlationId(), reply.eventId()));
            }
            case Failed f -> {
                p.refundFailed(r, f.failureCode(), now);
                r.resolved(f.via(), null);
                payments.flush();
                outbox.append(
                        PaymentEvents.refundFailed(p, r, reply.correlationId(), reply.eventId()));
            }
        }
        meters.counter("paystream.refunds.outcomes", "status", r.getStatus().name()).increment();
    }

    /**
     * Sends at most one due inquiry or retry, in its own transaction. A refund that fails for any
     * reason but a concurrent change is pushed back by {@link #POISON_DELAY} and counted, so it
     * can't block the others (the saga scheduler's rule).
     *
     * @return false when nothing was due
     */
    boolean actOnOneDue(Instant now) {
        AtomicReference<UUID> claimed = new AtomicReference<>();
        try {
            Boolean acted =
                    tx.execute(status -> {
                        Refund r = refunds.claimDue(now).orElse(null);
                        if (r == null) {
                            return false;
                        }
                        claimed.set(r.getId());
                        Payment p = payments.findById(r.getPaymentId()).orElseThrow();
                        RefundProcess.Command command =
                                process.onDue(p, r, captureRequestId(p), now);
                        refunds.saveAndFlush(r); // versioned: a reply handled meanwhile wins
                        if (command.data() instanceof RefundPaymentV1) {
                            // P11-4: the next try of a refund the bank never received
                            meters.counter("paystream.refunds.retries").increment();
                            send(command, p, now, null, null, "refund");
                        } else {
                            send(command, p, now, null, null, "inquire");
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
                    "Refund {} failed in the scheduler; retried in {}",
                    claimed.get(),
                    POISON_DELAY,
                    e);
            meters.counter("paystream.refunds.scheduler.failures").increment();
            tx.executeWithoutResult(status ->
                    refunds.findById(claimed.get())
                            .ifPresent(r -> r.sendAt(now.plus(POISON_DELAY), now)));
            return true;
        }
    }

    private void send(
            RefundProcess.Command command,
            Payment p,
            Instant now,
            String correlationId,
            String causation,
            String type) {
        outbox.append(
                Commands.envelope(
                        command.eventId(), command.data(), p, now, correlationId, causation));
        meters.counter("paystream.refunds.commands", "type", type).increment();
    }
}
