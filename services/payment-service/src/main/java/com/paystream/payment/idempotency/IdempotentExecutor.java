package com.paystream.payment.idempotency;

import com.paystream.common.error.ErrorCode;
import com.paystream.common.error.PaystreamException;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.function.Function;
import java.util.function.Supplier;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Runs a mutating request at most once per {@link IdempotencyScope} (design §2.2).
 *
 * <p><b>Fast path (Redis, {@link IdempotencyLeases}).</b> Take a 60 s lease on the key. If someone
 * holds it: a different fingerprint is 422; otherwise check MySQL, and replay if the work has
 * committed, else answer 409 {@code REQUEST_IN_PROGRESS} with {@code Retry-After: 1}. That turns a
 * burst of duplicates into instant 409s instead of database connections waiting on one lock. If
 * Redis is unreachable the fast path is skipped. Nothing below depends on it.
 *
 * <p><b>The guarantee (MySQL):</b>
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

    private static final Duration RETRY_IN_PROGRESS_AFTER = Duration.ofSeconds(1);

    private final IdempotencyRecordStore records;
    private final IdempotencyLeases leases;
    private final TransactionTemplate tx;
    private final IdempotencyProperties properties;
    private final Clock clock;
    private final MeterRegistry meters;

    public IdempotentExecutor(
            IdempotencyRecordStore records,
            IdempotencyLeases leases,
            TransactionTemplate tx,
            IdempotencyProperties properties,
            Clock clock,
            MeterRegistry meters) {
        this.records = records;
        this.leases = leases;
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
        IdempotencyLeases.Acquire lease = leases.tryAcquire(scope, call.fingerprint());
        if (lease instanceof IdempotencyLeases.Acquire.Held held) {
            if (!held.fingerprint().equals(call.fingerprint())) {
                count("reused");
                throw reused();
            }
            // Peek at MySQL before saying "in progress": the holder may have committed and then
            // crashed before marking the key COMPLETED (design §2.7, P4-6).
            Optional<IdempotentResult> committed = decide(scope, call, "replayed");
            if (committed.isPresent()) {
                if (!held.completed()) {
                    leases.complete(scope, call.fingerprint()); // repair the stale lease
                }
                return committed.get();
            }
            if (!held.completed()) {
                count("in_progress");
                throw PaystreamException.retryLater(
                        ErrorCode.REQUEST_IN_PROGRESS,
                        "A request with this Idempotency-Key is still being processed. Retry"
                                + " shortly with the same key.",
                        RETRY_IN_PROGRESS_AFTER);
            }
            // Redis says COMPLETED but MySQL has no record: Redis is wrong. MySQL decides below.
        }
        String token =
                lease instanceof IdempotencyLeases.Acquire.Acquired acquired
                        ? acquired.token()
                        : null;
        try {
            IdempotentResult result = executeOnce(scope, call, work, render);
            if (token != null) {
                leases.complete(scope, call.fingerprint());
            }
            return result;
        } catch (RuntimeException e) {
            if (token != null) {
                leases.release(scope, token); // a retry may run now, not after the lease expires
            }
            throw e;
        }
    }

    /** The MySQL path: look up, execute with the record in one transaction, look up again. */
    private <T> IdempotentResult executeOnce(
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
            throw reused();
        }
        count(outcome);
        return Optional.of(new IdempotentResult(found.get().response(), true));
    }

    private static PaystreamException reused() {
        return new PaystreamException(
                ErrorCode.IDEMPOTENCY_KEY_REUSED,
                "This Idempotency-Key was first used with a different request. Use a new key for a"
                        + " new request.");
    }

    private void count(String outcome) {
        meters.counter("paystream.idempotency.requests", "outcome", outcome).increment();
    }
}
