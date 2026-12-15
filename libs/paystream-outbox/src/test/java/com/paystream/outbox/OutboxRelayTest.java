package com.paystream.outbox;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.paystream.outbox.OutboxRelay.BatchResult;
import com.paystream.outbox.OutboxRelay.Outcome;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.concurrent.CompletableFuture;
import java.util.stream.LongStream;
import org.apache.kafka.common.errors.TimeoutException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** The relay's decisions, without a database or a broker (design §2.4). */
class OutboxRelayTest {

    private static final Fence FENCE = new Fence("me", 7);

    private final OutboxRepository repository = mock(OutboxRepository.class);
    private final LeaseKeeper keeper = mock(LeaseKeeper.class);
    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    private final List<Long> sent = new ArrayList<>();
    private OutboxProperties properties;

    @BeforeEach
    void setUp() {
        properties = OutboxProperties.defaults("me");
        when(keeper.fence()).thenReturn(Optional.of(FENCE));
        when(repository.markPublished(anyList(), eq(FENCE)))
                .thenAnswer(inv -> OptionalInt.of(((List<?>) inv.getArgument(0)).size()));
        when(repository.recordFailure(anyLong(), anyString(), eq(FENCE)))
                .thenReturn(OptionalInt.of(1));
    }

    private OutboxRelay relay(OutboxSender sender) {
        return new OutboxRelay(
                repository,
                sender,
                keeper,
                new OutboxMetrics(meters, keeper),
                properties,
                Duration.ofSeconds(2));
    }

    private static List<OutboxRow> rows(long... ids) {
        return LongStream.of(ids)
                .mapToObj(id ->
                        new OutboxRow(
                                id, "payment.created", 1, "t", "pay_" + id, new byte[] {1}, 0))
                .toList();
    }

    /** Sender that fails the given row ids and records what it was asked to send. */
    private OutboxSender failing(long... failIds) {
        return row -> {
            sent.add(row.id());
            for (long f : failIds) {
                if (row.id() == f) {
                    return CompletableFuture.failedFuture(new TimeoutException("no ack"));
                }
            }
            return CompletableFuture.completedFuture(null);
        };
    }

    @Test
    void allAcknowledgedRowsAreMarked() {
        when(repository.findPending(200)).thenReturn(rows(1, 2, 3));

        BatchResult result = relay(failing()).publishOnce();

        assertThat(result).isEqualTo(new BatchResult(Outcome.PUBLISHED, 3, 3));
        verify(repository).markPublished(List.of(1L, 2L, 3L), FENCE);
        verify(repository, never()).recordFailure(anyLong(), anyString(), any());
        assertThat(meters.counter("paystream.outbox.published", "topic", "t").count()).isEqualTo(3);
    }

    @Test
    void onlyTheSuccessfulPrefixIsMarked() {
        // 3 fails, 4 and 5 succeed: marking 4 and 5 could let a consumer see v4 before v3.
        when(repository.findPending(200)).thenReturn(rows(1, 2, 3, 4, 5));

        BatchResult result = relay(failing(3)).publishOnce();

        assertThat(result).isEqualTo(new BatchResult(Outcome.FAILED, 5, 2));
        verify(repository).markPublished(List.of(1L, 2L), FENCE);
        verify(repository).recordFailure(eq(3L), any(String.class), eq(FENCE));
        assertThat(
                        meters.counter(
                                        "paystream.outbox.publish.failures",
                                        "topic",
                                        "t",
                                        "reason",
                                        "TimeoutException")
                                .count())
                .isEqualTo(1);
    }

    @Test
    void aFirstRowFailureMarksNothing() {
        when(repository.findPending(200)).thenReturn(rows(1, 2));

        BatchResult result = relay(failing(1)).publishOnce();

        assertThat(result).isEqualTo(new BatchResult(Outcome.FAILED, 2, 0));
        verify(repository).markPublished(List.of(), FENCE);
        verify(repository).recordFailure(eq(1L), any(String.class), eq(FENCE));
    }

    @Test
    void rowsAfterASynchronousSendFailureAreNotEvenSent() {
        when(repository.findPending(200)).thenReturn(rows(1, 2, 3));
        OutboxSender sender =
                row -> {
                    sent.add(row.id());
                    if (row.id() == 2) {
                        throw new org.apache.kafka.common.errors.TimeoutException("no metadata");
                    }
                    return CompletableFuture.completedFuture(null);
                };

        BatchResult result = relay(sender).publishOnce();

        assertThat(sent).containsExactly(1L, 2L);
        assertThat(result).isEqualTo(new BatchResult(Outcome.FAILED, 3, 1));
        verify(repository).markPublished(List.of(1L), FENCE);
        verify(repository).recordFailure(eq(2L), any(String.class), eq(FENCE));
    }

    @Test
    void anAckThatNeverArrivesIsAFailureAfterTheSendTimeout() {
        when(repository.findPending(200)).thenReturn(rows(1, 2));
        OutboxSender sender =
                row ->
                        row.id() == 1
                                ? CompletableFuture.completedFuture(null)
                                : new CompletableFuture<>();
        OutboxRelay relay =
                new OutboxRelay(
                        repository,
                        sender,
                        keeper,
                        new OutboxMetrics(meters, keeper),
                        properties,
                        Duration.ofMillis(50));

        assertThat(relay.publishOnce()).isEqualTo(new BatchResult(Outcome.FAILED, 2, 1));
        verify(repository).recordFailure(eq(2L), any(String.class), eq(FENCE));
    }

    @Test
    void aNonLeaderDoesNothing() {
        when(keeper.fence()).thenReturn(Optional.empty());

        assertThat(relay(failing()).publishOnce().outcome()).isEqualTo(Outcome.NOT_LEADER);
        verify(repository, never()).findPending(anyInt());
    }

    @Test
    void aFencedOutMarkDropsLeadership() {
        when(repository.findPending(200)).thenReturn(rows(1, 2));
        when(repository.markPublished(anyList(), eq(FENCE))).thenReturn(OptionalInt.empty());

        BatchResult result = relay(failing()).publishOnce();

        assertThat(result.outcome()).isEqualTo(Outcome.LEASE_LOST);
        verify(keeper).lost();
        assertThat(meters.counter("paystream.outbox.fenced").count()).isEqualTo(1);
    }

    @Test
    void aFencedOutFailureRecordDropsLeadership() {
        when(repository.findPending(200)).thenReturn(rows(1));
        when(repository.recordFailure(anyLong(), anyString(), eq(FENCE)))
                .thenReturn(OptionalInt.empty());

        assertThat(relay(failing(1)).publishOnce().outcome()).isEqualTo(Outcome.LEASE_LOST);
        verify(keeper).lost();
    }

    @Test
    void emptyOutboxIsIdle() {
        when(repository.findPending(200)).thenReturn(List.of());

        assertThat(relay(failing()).publishOnce().outcome()).isEqualTo(Outcome.IDLE);
        verify(repository, never()).markPublished(anyList(), any());
    }

    @Test
    void aFullBatchRunsAgainAtOnceAndAPartialOneWaits() {
        OutboxRelay relay = relay(failing());

        assertThat(relay.pauseAfter(new BatchResult(Outcome.PUBLISHED, 200, 200))).isZero();
        assertThat(relay.pauseAfter(new BatchResult(Outcome.PUBLISHED, 3, 3)))
                .isEqualTo(properties.pollInterval());
        assertThat(relay.pauseAfter(new BatchResult(Outcome.IDLE, 0, 0)))
                .isEqualTo(properties.pollInterval());
        assertThat(relay.pauseAfter(new BatchResult(Outcome.NOT_LEADER, 0, 0)))
                .isEqualTo(properties.pollInterval());
    }

    @Test
    void failuresBackOffUpToTheCapAndSuccessResetsIt() {
        OutboxRelay relay = relay(failing());
        BatchResult failed = new BatchResult(Outcome.FAILED, 1, 0);

        Duration last = Duration.ZERO;
        for (int i = 0; i < 10; i++) {
            last = relay.pauseAfter(failed);
            assertThat(last).isLessThanOrEqualTo(properties.maxBackoff());
        }
        assertThat(last).isGreaterThanOrEqualTo(properties.maxBackoff().dividedBy(2));

        relay.pauseAfter(new BatchResult(Outcome.IDLE, 0, 0));
        assertThat(relay.pauseAfter(failed)).isLessThanOrEqualTo(properties.minBackoff());
    }
}
