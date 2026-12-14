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

/** Every branch of the MySQL path (design §2.2), with the store mocked. */
class IdempotentExecutorTest {

    private static final Instant NOW = Instant.parse("2026-12-14T10:00:00Z");
    private static final IdempotencyScope SCOPE =
            new IdempotencyScope(UUID.randomUUID(), false, "order-1");
    private static final IdempotentCall CALL =
            new IdempotentCall("order-1", "POST", "/v1/payments", "a".repeat(64));
    private static final StoredResponse STORED =
            new StoredResponse(201, "{\"id\":\"pay_1\"}", "payment", UUID.randomUUID());

    private final IdempotencyRecordStore store = mock(IdempotencyRecordStore.class);
    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    private final AtomicInteger transactions = new AtomicInteger();
    private final IdempotentExecutor executor =
            new IdempotentExecutor(
                    store,
                    new PassThroughTransactions(transactions),
                    new IdempotencyProperties(Duration.ofDays(7)),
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
