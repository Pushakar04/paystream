package com.paystream.reporting.messaging;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.paystream.reporting.ReportingProperties;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.sql.SQLException;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import org.apache.kafka.clients.consumer.Consumer;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.junit.jupiter.api.Test;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.dao.RecoverableDataAccessException;
import org.springframework.kafka.core.KafkaOperations;
import org.springframework.kafka.listener.ContainerProperties;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.kafka.listener.ListenerExecutionFailedException;
import org.springframework.kafka.listener.MessageListenerContainer;
import org.springframework.kafka.support.SendResult;
import org.springframework.transaction.TransactionSystemException;

/**
 * P7-8 with the Phase 11 classifier: database trouble (including a connection reset whose rollback
 * also fails, F11-n) is retried without limit; anything else is parked once.
 */
class ErrorHandlerTest {

    @SuppressWarnings("unchecked")
    private final KafkaOperations<Object, Object> dlt = mock(KafkaOperations.class);

    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    private final DefaultErrorHandler handler =
            KafkaConfig.errorHandler(
                    dlt,
                    new ReportingProperties.Consumer(
                            true,
                            1,
                            Duration.ofMillis(1),
                            Duration.ofMillis(2),
                            ReportingTopics.GROUP),
                    meters);
    private final ConsumerRecord<String, byte[]> record =
            new ConsumerRecord<>(
                    ReportingTopics.SOURCES.get(0).name(), 3, 42L, "pay_x", new byte[] {1});

    @Test
    void aBadRecordGoesToTheDeadLetterTopicOnce() {
        when(dlt.send(any(ProducerRecord.class)))
                .thenReturn(CompletableFuture.completedFuture(mock(SendResult.class)));

        assertThat(handle(new IllegalArgumentException("malformed"))).isTrue();

        verify(dlt)
                .send(
                        org.mockito.ArgumentMatchers.<ProducerRecord<Object, Object>>argThat(r ->
                                r.topic()
                                                .equals(
                                                        ReportingTopics.SOURCES.get(0).name()
                                                                + "."
                                                                + ReportingTopics.GROUP
                                                                + ".dlt")
                                        && r.partition() == 3));
        assertThat(meters.counter("paystream.consumer.dlt", "group", ReportingTopics.GROUP).count())
                .isEqualTo(1);
    }

    @Test
    void databaseTroubleIsRetriedEvenWhenTheRollbackFailsToo() {
        TransactionSystemException rollbackFailed =
                new TransactionSystemException(
                        "JDBC rollback failed", new SQLException("Connection is closed"));
        rollbackFailed.initApplicationException(
                new RecoverableDataAccessException("Communications link failure"));
        // Phase 14: COMMIT broke, then the rollback failed; Spring attaches no application
        // exception
        TransactionSystemException commitThenRollbackFailed =
                new TransactionSystemException(
                        "JDBC rollback failed", new SQLException("Connection is closed"));
        for (RuntimeException e :
                new RuntimeException[] {
                    new CannotAcquireLockException("lock wait timeout"),
                    new RecoverableDataAccessException("Communications link failure"),
                    rollbackFailed,
                    commitThenRollbackFailed,
                }) {
            for (int attempt = 0; attempt < 20; attempt++) { // unbounded: it never gives up
                assertThat(handle(e)).as(e.getClass().getSimpleName()).isFalse();
            }
        }
        verify(dlt, never()).send(any(ProducerRecord.class));
    }

    private boolean handle(RuntimeException cause) {
        MessageListenerContainer container = mock(MessageListenerContainer.class);
        when(container.isRunning()).thenReturn(true);
        when(container.getContainerProperties())
                .thenReturn(new ContainerProperties(ReportingTopics.SOURCES.get(0).name()));
        return handler.handleOne(
                new ListenerExecutionFailedException("listener failed", cause),
                record,
                mock(Consumer.class),
                container);
    }
}
