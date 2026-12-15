package com.paystream.outbox;

import com.paystream.events.EventCodec;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import javax.sql.DataSource;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.core.ProducerFactory;

/**
 * Wires the outbox into any service that has a {@link DataSource}.
 *
 * <p>The writer is always there. The relay (lease, sender, purge, threads) only runs with {@code
 * paystream.outbox.enabled=true} (the default) and a Kafka {@link ProducerFactory}.
 */
@AutoConfiguration(
        afterName = {
            "org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration",
            "org.springframework.boot.kafka.autoconfigure.KafkaAutoConfiguration",
            "org.springframework.boot.micrometer.metrics.autoconfigure.CompositeMeterRegistryAutoConfiguration"
        })
@ConditionalOnBean(DataSource.class)
@EnableConfigurationProperties(OutboxProperties.class)
public class OutboxAutoConfiguration {

    @Bean
    @ConditionalOnMissingBean
    public EventCodec eventCodec() {
        return new EventCodec();
    }

    @Bean
    @ConditionalOnMissingBean
    public OutboxRepository outboxRepository(DataSource dataSource) {
        return new OutboxRepository(dataSource);
    }

    @Bean
    @ConditionalOnMissingBean
    public OutboxWriter outboxWriter(OutboxRepository repository, EventCodec codec) {
        return new OutboxWriter(repository, codec);
    }

    @Configuration(proxyBeanMethods = false)
    @ConditionalOnBooleanProperty(name = "paystream.outbox.enabled", matchIfMissing = true)
    @ConditionalOnBean(ProducerFactory.class)
    static class RelayConfiguration {

        @Bean
        LeaseKeeper outboxLeaseKeeper(DataSource dataSource, OutboxProperties properties) {
            return new LeaseKeeper(
                    new RelayLease(dataSource), properties.instanceId(), properties.leaseTtl());
        }

        @Bean
        OutboxMetrics outboxMetrics(ObjectProvider<MeterRegistry> registry, LeaseKeeper keeper) {
            return new OutboxMetrics(registry.getIfAvailable(SimpleMeterRegistry::new), keeper);
        }

        @Bean(destroyMethod = "close")
        KafkaOutboxSender outboxSender(
                ProducerFactory<?, ?> producerFactory, OutboxProperties properties) {
            return KafkaOutboxSender.create(producerFactory, properties.producer());
        }

        @Bean
        OutboxRelay outboxRelay(
                OutboxRepository repository,
                KafkaOutboxSender sender,
                LeaseKeeper keeper,
                OutboxMetrics metrics,
                OutboxProperties properties) {
            return new OutboxRelay(
                    repository, sender, keeper, metrics, properties, sender.sendTimeout());
        }

        @Bean
        OutboxPurgeJob outboxPurgeJob(
                OutboxRepository repository,
                LeaseKeeper keeper,
                OutboxMetrics metrics,
                OutboxProperties properties) {
            return new OutboxPurgeJob(repository, keeper, metrics, properties);
        }

        @Bean
        OutboxRuntime outboxRuntime(
                OutboxRelay relay,
                LeaseKeeper keeper,
                OutboxPurgeJob purgeJob,
                OutboxMetrics metrics,
                OutboxRepository repository,
                OutboxProperties properties) {
            return new OutboxRuntime(relay, keeper, purgeJob, metrics, repository, properties);
        }
    }
}
