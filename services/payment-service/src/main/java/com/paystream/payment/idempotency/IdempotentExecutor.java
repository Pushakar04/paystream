package com.paystream.payment.idempotency;

import com.paystream.common.error.ErrorCode;
import com.paystream.common.error.PaystreamException;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.time.Instant;
import java.util.Optional;
import java.util.function.Function;
import java.util.function.Supplier;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Runs a mutating request at most once per {@link IdempotencyScope} (design §2.2, MySQL path).
 *
 * <ol>
 *   <li><b>Look up</b> the scope. A committed record answers the request: same fingerprint → replay
 *       its response; different → 422 {@code IDEMPOTENCY_KEY_REUSED}. Nothing runs.
 *   <li><b>Execute</b>: one transaction holding the business work <i>and</i> the record insert. The
 *       primary key on {@code (merchant, mode, key)} means two transactions can't both commit, so
 *       the work can't commit twice. This is the guarantee; Redis (PR 4b) only makes it cheaper.
 *   <li><b>On any failure</b>, look up again before reporting it. A concurrent request with the
 *       same key may have committed first, and then this request's failure is just the symptom of
 *       losing that race: a duplicate key on the insert, or for a cancel, "already CANCELLED" from
 *       the state machine. The client asked for exactly what the winner did, so it gets the
 *       winner's response. If no record exists, the failure is real and is reported unchanged.
 * </ol>
 *
 * <p>Only committed work is recorded (design §2.4): a validation error or a state conflict rolls
 * back, leaves no record, and is evaluated afresh on retry.
 */
@Component
public class IdempotentExecutor {

    private final IdempotencyRecordStore records;
    private final TransactionTemplate tx;
    private final IdempotencyProperties properties;
    private final Clock clock;
    private final MeterRegistry meters;

    public IdempotentExecutor(
            IdempotencyRecordStore records,
            TransactionTemplate tx,
            IdempotencyProperties properties,
            Clock clock,
            MeterRegistry meters) {
        this.records = records;
        this.tx = tx;
        this.properties = properties;
        this.clock = clock;
        this.meters = meters;
    }

    /**
     * @param work the business change; runs inside the transaction and must not open its own
     * @param render turns the work's result into the response to send and store; also runs inside
     *     the transaction, before commit
     */
    public <T> IdempotentResult execute(
            IdempotencyScope scope,
            IdempotentCall call,
            Supplier<T> work,
            Function<T, StoredResponse> render) {
        Optional<IdempotentResult> earlier = decide(scope, call, "replayed");
        if (earlier.isPresent()) {
            return earlier.get();
        }
        StoredResponse response;
        try {
            response =
                    tx.execute(status -> {
                        StoredResponse r = render.apply(work.get());
                        Instant now = clock.instant();
                        records.insert(scope, call, r, now, now.plus(properties.retention()));
                        return r;
                    });
        } catch (RuntimeException failure) {
            Optional<IdempotentResult> winner = decide(scope, call, "lost_race");
            if (winner.isPresent()) {
                return winner.get();
            }
            throw failure;
        }
        count("executed");
        return new IdempotentResult(response, false);
    }

    /** The answer a committed record gives, if there is one; {@code outcome} labels the metric. */
    private Optional<IdempotentResult> decide(
            IdempotencyScope scope, IdempotentCall call, String outcome) {
        Optional<IdempotencyRecordStore.Found> found = records.find(scope);
        if (found.isEmpty()) {
            return Optional.empty();
        }
        if (!found.get().fingerprint().equals(call.fingerprint())) {
            count("reused");
            throw new PaystreamException(
                    ErrorCode.IDEMPOTENCY_KEY_REUSED,
                    "This Idempotency-Key was first used with a different request. Use a new key"
                            + " for a new request.");
        }
        count(outcome);
        return Optional.of(new IdempotentResult(found.get().response(), true));
    }

    private void count(String outcome) {
        meters.counter("paystream.idempotency.requests", "outcome", outcome).increment();
    }
}
