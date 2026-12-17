package com.paystream.authorization.infrastructure;

import com.paystream.authorization.acquirer.AcquirerClient;
import com.paystream.authorization.acquirer.AcquirerProperties;
import com.paystream.authorization.acquirer.AcquirerResilience;
import com.paystream.authorization.acquirer.ResilienceProperties;
import com.paystream.authorization.application.AttemptRepository;
import com.paystream.authorization.application.AttemptService;
import com.paystream.authorization.application.CommandHandler;
import com.paystream.authorization.application.Replies;
import com.paystream.outbox.OutboxWriter;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** Plain constructors, wired here: the application classes don't depend on Spring annotations. */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties({AcquirerProperties.class, ResilienceProperties.class})
public class ServiceConfig {

    @Bean
    Clock clock() {
        return Clock.systemUTC();
    }

    @Bean
    AcquirerResilience acquirerResilience(ResilienceProperties properties, MeterRegistry meters) {
        return AcquirerResilience.of(properties, meters);
    }

    @Bean
    AcquirerClient acquirerClient(
            AcquirerProperties properties, AcquirerResilience resilience, MeterRegistry meters) {
        return new AcquirerClient(properties, resilience, meters);
    }

    @Bean
    AttemptRepository attemptRepository(JdbcTemplate jdbc) {
        return new AttemptRepository(jdbc);
    }

    @Bean
    AttemptService attemptService(
            AttemptRepository attempts,
            AcquirerClient acquirer,
            AcquirerProperties properties,
            OutboxWriter outbox,
            Clock clock,
            PlatformTransactionManager transactions,
            MeterRegistry meters) {
        return new AttemptService(
                attempts,
                acquirer,
                properties,
                outbox,
                new Replies(clock),
                new TransactionTemplate(transactions),
                meters);
    }

    @Bean
    CommandHandler commandHandler(AttemptService attempts) {
        return new CommandHandler(attempts);
    }
}
