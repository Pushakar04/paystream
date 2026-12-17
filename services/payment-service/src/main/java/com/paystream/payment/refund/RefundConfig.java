package com.paystream.payment.refund;

import com.paystream.inbox.Inbox;
import com.paystream.outbox.OutboxWriter;
import com.paystream.payment.infrastructure.PaymentRepository;
import com.paystream.payment.infrastructure.RefundRepository;
import com.paystream.payment.saga.SagaProperties;
import com.paystream.payment.saga.SagaRepository;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The refund processor's beans. It shares the saga's settings ({@code paystream.saga.overdue-after,
 * inquiry-backoff, scheduler.*}) and its reply consumer: same bank, same rules (as built §13.2).
 */
@Configuration(proxyBeanMethods = false)
public class RefundConfig {

    @Bean
    RefundProcess refundProcess(SagaProperties properties) {
        return new RefundProcess(properties);
    }

    @Bean
    RefundProcessor refundProcessor(
            PaymentRepository payments,
            RefundRepository refunds,
            SagaRepository sagas,
            RefundProcess process,
            OutboxWriter outbox,
            Inbox inbox,
            TransactionTemplate tx,
            Clock clock,
            MeterRegistry meters) {
        return new RefundProcessor(
                payments, refunds, sagas, process, outbox, inbox, tx, clock, meters);
    }

    @Bean
    RefundScheduler refundScheduler(
            RefundProcessor processor,
            RefundRepository refunds,
            SagaProperties properties,
            Clock clock,
            MeterRegistry meters) {
        return new RefundScheduler(processor, refunds, properties, clock, meters);
    }

    /** Off in integration tests, which call {@link RefundScheduler#runDue} with their own "now". */
    @Configuration(proxyBeanMethods = false)
    @ConditionalOnBooleanProperty("paystream.saga.scheduler.enabled")
    static class Schedule {

        private final RefundScheduler scheduler;

        Schedule(RefundScheduler scheduler) {
            this.scheduler = scheduler;
        }

        @Scheduled(
                fixedDelayString = "${paystream.saga.scheduler.interval}",
                initialDelayString = "${paystream.saga.scheduler.interval}")
        void run() {
            scheduler.run();
        }
    }
}
