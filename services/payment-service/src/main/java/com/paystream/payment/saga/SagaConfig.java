package com.paystream.payment.saga;

import com.paystream.events.EventCodec;
import com.paystream.events.TopicSpec;
import com.paystream.inbox.Inbox;
import com.paystream.outbox.OutboxWriter;
import com.paystream.payment.infrastructure.PaymentRepository;
import com.paystream.payment.refund.RefundProcessor;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import org.apache.kafka.common.TopicPartition;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.kafka.core.ConsumerFactory;
import org.springframework.kafka.core.KafkaOperations;
import org.springframework.kafka.listener.ConcurrentMessageListenerContainer;
import org.springframework.kafka.listener.ContainerProperties;
import org.springframework.kafka.listener.ContainerProperties.AckMode;
import org.springframework.kafka.listener.DeadLetterPublishingRecoverer;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.util.backoff.ExponentialBackOff;

/**
 * The saga's beans, its reply consumer and its scheduler.
 *
 * <p>Consumer failure policy (P7-8, design §2.9): the database down or busy, a deadlock, an
 * optimistic-lock conflict (the merchant acted concurrently) are retried with exponential backoff
 * and no limit, blocking the partition so one payment's replies stay in order. Anything else (an
 * undecodable reply, a {@link SagaViolationException}, an illegal transition) goes to the
 * dead-letter topic at once; the saga then shows as overdue.
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(SagaProperties.class)
public class SagaConfig {

    @Bean
    PaymentSaga paymentSaga(SagaProperties properties) {
        return new PaymentSaga(properties);
    }

    @Bean
    SagaService sagaService(
            PaymentRepository payments,
            SagaRepository sagas,
            PaymentSaga saga,
            OutboxWriter outbox,
            Inbox inbox,
            TransactionTemplate tx,
            Clock clock,
            MeterRegistry meters) {
        return new SagaService(payments, sagas, saga, outbox, inbox, tx, clock, meters);
    }

    @Bean
    SagaScheduler sagaScheduler(
            SagaService service,
            SagaRepository sagas,
            SagaProperties properties,
            Clock clock,
            MeterRegistry meters) {
        return new SagaScheduler(service, sagas, properties, clock, meters);
    }

    /** Off in integration tests, which call {@link SagaScheduler#runDue} with their own "now". */
    @Configuration(proxyBeanMethods = false)
    @ConditionalOnBooleanProperty("paystream.saga.scheduler.enabled")
    static class Schedule {

        private final SagaScheduler scheduler;

        Schedule(SagaScheduler scheduler) {
            this.scheduler = scheduler;
        }

        @Scheduled(
                fixedDelayString = "${paystream.saga.scheduler.interval}",
                initialDelayString = "${paystream.saga.scheduler.interval}")
        void run() {
            scheduler.run();
        }
    }

    @Bean
    @ConditionalOnBooleanProperty("paystream.saga.consumer.enabled")
    ConcurrentMessageListenerContainer<String, byte[]> replyListener(
            ConsumerFactory<?, ?> consumers,
            KafkaOperations<?, ?> dltProducer,
            EventCodec codec,
            SagaService service,
            RefundProcessor refunds,
            SagaProperties properties,
            MeterRegistry meters) {
        ContainerProperties container = new ContainerProperties(SagaTopics.REPLIES.name());
        container.setGroupId(SagaService.GROUP);
        container.setAckMode(AckMode.RECORD); // commit each reply once its transaction committed
        container.setMessageListener(new ReplyListener(codec, service, refunds));
        ConcurrentMessageListenerContainer<String, byte[]> listener =
                new ConcurrentMessageListenerContainer<>(cast(consumers), container);
        listener.setConcurrency(properties.consumer().concurrency());
        listener.setCommonErrorHandler(
                errorHandler(
                        dltProducer,
                        properties.consumer(),
                        meters,
                        SagaTopics.REPLIES_DLT,
                        SagaService.GROUP));
        return listener;
    }

    /**
     * The failure policy above, shared by the reply consumer and the resolution consumer (Phase
     * 9d); each dead-letters to its own {@code <topic>.<group>.dlt}.
     */
    public static DefaultErrorHandler errorHandler(
            KafkaOperations<?, ?> dltProducer,
            SagaProperties.Consumer properties,
            MeterRegistry meters,
            TopicSpec deadLetterTopic,
            String group) {
        DeadLetterPublishingRecoverer deadLetters =
                new DeadLetterPublishingRecoverer(
                        dltProducer,
                        (record, e) ->
                                new TopicPartition(deadLetterTopic.name(), record.partition()));
        ExponentialBackOff backOff =
                new ExponentialBackOff(properties.retryInitial().toMillis(), 2.0);
        backOff.setMaxInterval(properties.retryMax().toMillis()); // no max elapsed time or attempts
        DefaultErrorHandler handler =
                new DefaultErrorHandler(
                        (record, e) -> {
                            deadLetters.accept(record, e); // throws if the DLT write fails
                            meters.counter("paystream.consumer.dlt", "group", group).increment();
                        },
                        backOff);
        handler.defaultFalse();
        handler.addRetryableExceptions(
                TransientDataAccessException.class, // lock wait timeout, deadlock
                OptimisticLockingFailureException.class, // the merchant changed the payment
                DataAccessResourceFailureException.class, // cannot get a connection
                CannotCreateTransactionException.class); // MySQL down when the TX begins
        handler.setCommitRecovered(true);
        return handler;
    }

    /** Boot's factory is configured with String/byte[] deserializers in application.yml. */
    @SuppressWarnings("unchecked")
    public static ConsumerFactory<String, byte[]> cast(ConsumerFactory<?, ?> factory) {
        return (ConsumerFactory<String, byte[]>) factory;
    }
}
