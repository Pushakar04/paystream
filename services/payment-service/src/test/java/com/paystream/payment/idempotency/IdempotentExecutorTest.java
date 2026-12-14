package com.paystream.payment.idempotency;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.paystream.common.error.ErrorCode;
import com.paystream.common.error.PaystreamException;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Every branch of design §2.2 with the store mocked. The first group runs with Redis unavailable
 * (the MySQL path alone); the second covers each answer the Redis fast path can give.
 */
class IdempotentExecutorTest {

    private static final Instant NOW = Instant.parse("2026-12-14T10:00:00Z");
    private static final IdempotencyScope SCOPE =
            new IdempotencyScope(UUID.randomUUID(), false, "order-1");
    private static final IdempotentCall CALL =
            new IdempotentCall("order-1", "POST", "/v1/payments", "a".repeat(64));
    private static final StoredResponse STORED =
            new StoredResponse(201, "{\"id\":\"pay_1\"}", "payment", UUID.randomUUID());

    private final IdempotencyRecordStore store = mock(IdempotencyRecordStore.class);
    private final IdempotencyLeases leases = mock(IdempotencyLeases.class);

    {
        when(leases.tryAcquire(any(), any()))
                .thenReturn(new IdempotencyLeases.Acquire.Unavailable());
    }

    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    private final AtomicInteger transactions = new AtomicInteger();
    private final IdempotentExecutor executor =
            new IdempotentExecutor(
                    store,
                    leases,
                    new PassThroughTransactions(transactions),
                    new IdempotencyProperties(
                            Duration.ofDays(7),
                            Duration.ofSeconds(60),
                            Duration.ofHours(24),
                            new IdempotencyProperties.Purge(true, Duration.ofHours(1), 1000, 50)),
                    Clock.fixed(NOW, ZoneOffset.UTC),
                    meters);

    private final AtomicInteger workRuns = new AtomicInteger();
    private final Supplier<String> work = () -> "result-" + workRuns.incrementAndGet();

    private IdempotentResult run(Supplier<String> w) {
        return executor.execute(SCOPE, CALL, w, r -> STORED);
    }

    private double count(String outcome) {
        return meters.counter("paystream.idempotency.requests", "outcome", outcome).count();
    }

    @Test
    void firstRequestRunsTheWorkAndRecordsItInTheSameTransaction() {
        when(store.find(SCOPE)).thenReturn(Optional.empty());

        IdempotentResult result = run(work);

        assertThat(result.replayed()).isFalse();
        assertThat(result.response()).isEqualTo(STORED);
        assertThat(workRuns).hasValue(1);
        assertThat(transactions).hasValue(1);
        verify(store).insert(SCOPE, CALL, STORED, NOW, NOW.plus(Duration.ofDays(7)));
        assertThat(count("executed")).isOne();
    }

    @Test
    void aCommittedRecordWithTheSameFingerprintIsReplayedWithoutRunningAnything() {
        when(store.find(SCOPE))
                .thenReturn(
                        Optional.of(new IdempotencyRecordStore.Found(CALL.fingerprint(), STORED)));

        IdempotentResult result = run(work);

        assertThat(result.replayed()).isTrue();
        assertThat(result.response()).isEqualTo(STORED);
        assertThat(workRuns).hasValue(0);
        assertThat(transactions).hasValue(0);
        verify(store, never()).insert(any(), any(), any(), any(), any());
        assertThat(count("replayed")).isOne();
    }

    @Test
    void aCommittedRecordWithAnotherFingerprintIs422AndNothingRuns() {
        when(store.find(SCOPE))
                .thenReturn(Optional.of(new IdempotencyRecordStore.Found("b".repeat(64), STORED)));

        assertThatThrownBy(() -> run(work))
                .isInstanceOfSatisfying(
                        PaystreamException.class,
                        e -> assertThat(e.errorCode()).isEqualTo(ErrorCode.IDEMPOTENCY_KEY_REUSED));
        assertThat(workRuns).hasValue(0);
        assertThat(count("reused")).isOne();
    }

    @Test
    void losingTheInsertRaceReplaysTheWinner() {
        // Not there at the first look; committed by a concurrent request by the second.
        when(store.find(SCOPE))
                .thenReturn(Optional.empty())
                .thenReturn(
                        Optional.of(new IdempotencyRecordStore.Found(CALL.fingerprint(), STORED)));
        doThrow(new DuplicateKeyException("PRIMARY"))
                .when(store)
                .insert(any(), any(), any(), any(), any());

        IdempotentResult result = run(work);

        assertThat(result.replayed()).isTrue();
        assertThat(result.response()).isEqualTo(STORED);
        assertThat(count("lost_race")).isOne();
        assertThat(count("replayed")).isZero(); // counted once, as the race it was
    }

    @Test
    void aBusinessErrorCausedByTheWinnerAlsoReplays() {
        // Two cancels with one key: the loser's work sees "already CANCELLED" (design §2.2 C).
        when(store.find(SCOPE))
                .thenReturn(Optional.empty())
                .thenReturn(
                        Optional.of(new IdempotencyRecordStore.Found(CALL.fingerprint(), STORED)));

        IdempotentResult result =
                run(() -> {
                    throw new PaystreamException(
                            ErrorCode.INVALID_STATE_TRANSITION, "already CANCELLED");
                });

        assertThat(result.replayed()).isTrue();
    }

    @Test
    void aRaceWonByADifferentRequestIs422() {
        when(store.find(SCOPE))
                .thenReturn(Optional.empty())
                .thenReturn(Optional.of(new IdempotencyRecordStore.Found("b".repeat(64), STORED)));
        doThrow(new DuplicateKeyException("PRIMARY"))
                .when(store)
                .insert(any(), any(), any(), any(), any());

        assertThatThrownBy(() -> run(work))
                .isInstanceOfSatisfying(
                        PaystreamException.class,
                        e -> assertThat(e.errorCode()).isEqualTo(ErrorCode.IDEMPOTENCY_KEY_REUSED));
    }

    @Test
    void aRealFailureIsReportedUnchangedAndLeavesNoRecord() {
        when(store.find(SCOPE)).thenReturn(Optional.empty());
        PaystreamException invalid =
                new PaystreamException(ErrorCode.VALIDATION_FAILED, "currency is not supported.");

        assertThatThrownBy(() ->
                        run(() -> {
                            throw invalid;
                        }))
                .isSameAs(invalid);
        verify(store, never()).insert(any(), any(), any(), any(), any());
        assertThat(count("executed")).isZero();
    }

    @Test
    void onlySuccessesCanBeStored() {
        assertThatThrownBy(() -> new StoredResponse(409, "{}", "payment", UUID.randomUUID()))
                .isInstanceOf(IllegalArgumentException.class);
    }

    // ---- Redis fast path ----

    private void redisSays(IdempotencyLeases.Acquire answer) {
        when(leases.tryAcquire(SCOPE, CALL.fingerprint())).thenReturn(answer);
    }

    private static IdempotencyLeases.Acquire.Held held(boolean completed, String fingerprint) {
        return new IdempotencyLeases.Acquire.Held(completed, fingerprint);
    }

    @Test
    void anAcquiredLeaseIsMarkedCompletedAfterTheCommit() {
        redisSays(new IdempotencyLeases.Acquire.Acquired("t1"));
        when(store.find(SCOPE)).thenReturn(Optional.empty());

        assertThat(run(work).replayed()).isFalse();
        verify(leases).complete(SCOPE, CALL.fingerprint());
        verify(leases, never()).release(any(), any());
    }

    @Test
    void anAcquiredLeaseIsReleasedWithItsTokenWhenTheRequestFails() {
        redisSays(new IdempotencyLeases.Acquire.Acquired("t1"));
        when(store.find(SCOPE)).thenReturn(Optional.empty());

        assertThatThrownBy(() ->
                        run(() -> {
                            throw new PaystreamException(ErrorCode.VALIDATION_FAILED, "bad.");
                        }))
                .isInstanceOf(PaystreamException.class);
        verify(leases).release(SCOPE, "t1");
        verify(leases, never()).complete(any(), any());
    }

    @Test
    void aLeaseHeldForADifferentRequestIs422WithoutTouchingMySql() {
        redisSays(held(false, "b".repeat(64)));

        assertThatThrownBy(() -> run(work))
                .isInstanceOfSatisfying(
                        PaystreamException.class,
                        e -> assertThat(e.errorCode()).isEqualTo(ErrorCode.IDEMPOTENCY_KEY_REUSED));
        verify(store, never()).find(any());
        assertThat(workRuns).hasValue(0);
    }

    @Test
    void aLeaseInProgressWithNothingCommittedIs409RetryAfterOneSecond() {
        redisSays(held(false, CALL.fingerprint()));
        when(store.find(SCOPE)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> run(work))
                .isInstanceOfSatisfying(
                        PaystreamException.class,
                        e -> {
                            assertThat(e.errorCode()).isEqualTo(ErrorCode.REQUEST_IN_PROGRESS);
                            assertThat(e.retryAfter()).contains(Duration.ofSeconds(1));
                        });
        assertThat(workRuns).hasValue(0);
        assertThat(transactions).hasValue(0);
        assertThat(count("in_progress")).isOne();
    }

    @Test
    void aLeaseLeftInProgressByACrashAfterCommitIsReplayedAndRepaired() {
        redisSays(held(false, CALL.fingerprint()));
        when(store.find(SCOPE))
                .thenReturn(
                        Optional.of(new IdempotencyRecordStore.Found(CALL.fingerprint(), STORED)));

        IdempotentResult result = run(work);

        assertThat(result.replayed()).isTrue();
        assertThat(workRuns).hasValue(0);
        verify(leases).complete(SCOPE, CALL.fingerprint()); // no more 409s for this key
    }

    @Test
    void aCompletedKeyIsReplayedFromMySql() {
        redisSays(held(true, CALL.fingerprint()));
        when(store.find(SCOPE))
                .thenReturn(
                        Optional.of(new IdempotencyRecordStore.Found(CALL.fingerprint(), STORED)));

        assertThat(run(work).replayed()).isTrue();
        verify(leases, never()).complete(any(), any());
    }

    @Test
    void redisSayingCompletedWithoutAMySqlRecordIsIgnored() {
        // MySQL is the authority: a stale Redis entry must not block the request forever.
        redisSays(held(true, CALL.fingerprint()));
        when(store.find(SCOPE)).thenReturn(Optional.empty());

        IdempotentResult result = run(work);

        assertThat(result.replayed()).isFalse();
        assertThat(workRuns).hasValue(1);
    }

    @Test
    void redisUnavailableMeansTheMySqlPathAloneWithNoLeaseCalls() {
        when(store.find(SCOPE)).thenReturn(Optional.empty());

        assertThat(run(work).replayed()).isFalse();
        verify(leases, never()).complete(any(), any());
        verify(leases, never()).release(any(), any());
    }

    /** Runs the callback directly; the real transaction behaviour is covered by the ITs. */
    private static final class PassThroughTransactions extends TransactionTemplate {
        private final AtomicInteger count;

        PassThroughTransactions(AtomicInteger count) {
            this.count = count;
        }

        @Override
        public <T> T execute(TransactionCallback<T> action) {
            count.incrementAndGet();
            TransactionStatus status = new SimpleTransactionStatus();
            return action.doInTransaction(status);
        }
    }
}
