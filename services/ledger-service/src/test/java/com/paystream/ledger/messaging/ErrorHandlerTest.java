package com.paystream.ledger.messaging;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.paystream.ledger.application.ConflictingFactException;
import com.paystream.ledger.domain.LedgerViolation;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.sql.SQLException;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import org.apache.kafka.clients.consumer.Consumer;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.junit.jupiter.api.Test;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.RecoverableDataAccessException;
import org.springframework.kafka.core.KafkaOperations;
import org.springframework.kafka.listener.ContainerProperties;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.kafka.listener.ListenerExecutionFailedException;
import org.springframework.kafka.listener.MessageListenerContainer;
import org.springframework.kafka.support.SendResult;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.transaction.TransactionSystemException;

/** P7-8 applied to the ledger: database trouble waits and retries; a bad event is parked once. */
class ErrorHandlerTest {

    @SuppressWarnings("unchecked")
    private final KafkaOperations<Object, Object> dlt = mock(KafkaOperations.class);

    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    private final DefaultErrorHandler handler =
            KafkaConfig.errorHandler(
                    dlt,
                    new ConsumerProperties(true, 1, Duration.ofMillis(1), Duration.ofMillis(2)),
                    meters);
    private final ConsumerRecord<String, byte[]> record =
            new ConsumerRecord<>(LedgerTopics.SOURCE.name(), 7, 42L, "pay_x", new byte[] {1});

    @Test
    void badEventsGoToTheDeadLetterTopicOnTheirSamePartition() {
        RuntimeException[] bad = {
            new RejectedEventException("malformed"),
            new ConflictingFactException("same capture, other amount"),
            new LedgerViolation("unbalanced"),
        };
        for (RuntimeException e : bad) {
            reset(dlt);
            when(dlt.send(any(ProducerRecord.class)))
                    .thenReturn(CompletableFuture.completedFuture(mock(SendResult.class)));

            assertThat(handle(e)).as(e.getClass().getSimpleName()).isTrue();
            verify(dlt)
                    .send(
                            org.mockito.ArgumentMatchers.<ProducerRecord<Object, Object>>argThat(
                                    r ->
                                            r.topic().equals(LedgerTopics.DLT.name())
                                                    && r.partition() == 7));
        }
        assertThat(meters.counter("paystream.consumer.dlt", "group", LedgerTopics.GROUP).count())
                .isEqualTo(bad.length);
    }

    @Test
    void transientDatabaseErrorsAreRetriedNeverDeadLettered() {
        for (RuntimeException e :
                new RuntimeException[] {
                    new CannotAcquireLockException("lock wait timeout"),
                    new DataAccessResourceFailureException("no connection"),
                    new CannotCreateTransactionException("MySQL down"),
                }) {
            for (int attempt = 0; attempt < 20; attempt++) { // unbounded: it never gives up
                assertThat(handle(e)).isFalse();
            }
        }
        verify(dlt, never()).send(any(ProducerRecord.class));
    }

    /**
     * F11-n: a connection reset mid-transaction. The statement's exception, and what Spring throws
     * when the rollback then fails on the dead connection too.
     */
    @Test
    void aConnectionResetMidTransactionIsRetriedEvenWhenTheRollbackFails() {
        for (RuntimeException e :
                new RuntimeException[] {
                    new RecoverableDataAccessException("Communications link failure"),
                    rollbackFailedAfter(
                            new RecoverableDataAccessException("Communications link failure")),
                }) {
            for (int attempt = 0; attempt < 20; attempt++) {
                assertThat(handle(e)).as(e.getClass().getSimpleName()).isFalse();
            }
        }
        verify(dlt, never()).send(any(ProducerRecord.class));
    }

    /** What Spring throws when the rollback fails too (Hikari: "Connection is closed"). */
    private static TransactionSystemException rollbackFailedAfter(RuntimeException original) {
        TransactionSystemException e =
                new TransactionSystemException(
                        "JDBC rollback failed", new SQLException("Connection is closed"));
        e.initApplicationException(original);
        return e;
    }

    private boolean handle(RuntimeException cause) {
        MessageListenerContainer container = mock(MessageListenerContainer.class);
        when(container.isRunning()).thenReturn(true);
        when(container.getContainerProperties())
                .thenReturn(new ContainerProperties(LedgerTopics.SOURCE.name()));
        return handler.handleOne(
                new ListenerExecutionFailedException("listener failed", cause),
                record,
                mock(Consumer.class),
                container);
    }
}
