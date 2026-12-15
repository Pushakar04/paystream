package com.paystream.inbox;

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
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Wires {@link Inbox} and {@link InboxPurgeJob} in any service that has a {@link DataSource} and
 * this library on its classpath. The service still owns its table (copy of {@code inbox.sql}).
 */
@AutoConfiguration(
        afterName = {
            "org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration",
            "org.springframework.boot.jdbc.autoconfigure.JdbcTemplateAutoConfiguration",
            "org.springframework.boot.micrometer.metrics.autoconfigure.CompositeMeterRegistryAutoConfiguration"
        })
@ConditionalOnBean(DataSource.class)
@EnableConfigurationProperties(InboxProperties.class)
public class InboxAutoConfiguration {

    @Bean
    @ConditionalOnMissingBean
    public Inbox inbox(DataSource dataSource, ObjectProvider<MeterRegistry> meters) {
        return new Inbox(
                new JdbcTemplate(dataSource), meters.getIfAvailable(SimpleMeterRegistry::new));
    }

    @Bean
    @ConditionalOnMissingBean
    @ConditionalOnBooleanProperty(name = "paystream.inbox.purge-enabled", matchIfMissing = true)
    public InboxPurgeJob inboxPurgeJob(
            DataSource dataSource,
            InboxProperties properties,
            ObjectProvider<MeterRegistry> meters) {
        return new InboxPurgeJob(
                new JdbcTemplate(dataSource),
                properties,
                meters.getIfAvailable(SimpleMeterRegistry::new));
    }
}
