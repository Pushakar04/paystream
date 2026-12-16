package com.paystream.payment.application;

import com.paystream.outbox.OutboxWriter;
import com.paystream.payment.application.events.PaymentEvents;
import com.paystream.payment.domain.Payment;
import com.paystream.payment.domain.PaymentStatus;
import com.paystream.payment.infrastructure.PaymentRepository;
import com.paystream.payment.saga.SagaService;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Instant;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Moves payments past their {@code expires_at} to {@code EXPIRED}: {@code CREATED} ones never
 * confirmed, and (Phase 7, P7-11) {@code AUTHORIZED} ones never captured, whose hold is then voided
 * by the saga in the same transaction.
 *
 * <p>Safe with any number of instances: each batch is claimed with {@code FOR UPDATE SKIP LOCKED}
 * and expired in one transaction (Phase 3 design §2.4). A crash mid-batch rolls back and the next
 * run retries: expiry can be late, never lost or doubled. Correctness never depends on it running
 * on time: from Phase 7, {@code confirm} checks {@code expires_at} itself.
 */
@Component
public class ExpirySweeper {

    private static final Logger log = LoggerFactory.getLogger(ExpirySweeper.class);

    /** The states that wait with a deadline in {@code expires_at} (P7-11). */
    static final List<PaymentStatus> WAITING_STATES =
            List.of(PaymentStatus.CREATED, PaymentStatus.AUTHORIZED);

    private final PaymentRepository payments;
    private final TransactionTemplate tx;
    private final PaymentProperties.Sweeper config;
    private final Counter expired;
    private final OutboxWriter outbox;
    private final SagaService saga;

    public ExpirySweeper(
            PaymentRepository payments,
            TransactionTemplate tx,
            PaymentProperties properties,
            MeterRegistry meters,
            OutboxWriter outbox,
            SagaService saga) {
        this.outbox = outbox;
        this.saga = saga;
        this.payments = payments;
        this.tx = tx;
        this.config = properties.sweeper();
        this.expired = meters.counter("paystream.payments.transitions", "to", "EXPIRED");
    }

    /**
     * Expires due payments in batches until none are left or the per-run cap is reached.
     *
     * @return how many payments this call expired
     */
    public int expireDue(Instant now) {
        int total = 0;
        for (PaymentStatus waiting : WAITING_STATES) {
            for (int batch = 0; batch < config.maxBatchesPerRun(); batch++) {
                int n = expireOneBatch(waiting, now);
                total += n;
                if (n < config.batchSize()) {
                    break;
                }
            }
        }
        if (total > 0) {
            log.info("Expired {} payments", total);
        }
        return total;
    }

    int expireOneBatch(PaymentStatus waiting, Instant now) {
        Integer n =
                tx.execute(status -> {
                    List<Payment> due =
                            payments.claimExpired(waiting.name(), now, config.batchSize());
                    List<PaymentStatus> previous = due.stream().map(Payment::getStatus).toList();
                    List<Boolean> holds = due.stream().map(p -> p.expire(now)).toList();
                    // versioned UPDATEs now, so each event carries the new version
                    payments.flush();
                    for (int i = 0; i < due.size(); i++) {
                        outbox.append(PaymentEvents.expired(due.get(i), previous.get(i)));
                        if (holds.get(i)) {
                            saga.releaseHold(due.get(i), now, null);
                        }
                    }
                    return due.size();
                });
        expired.increment(n);
        return n;
    }
}
