package com.paystream.inbox;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import javax.sql.DataSource;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

@SpringBootConfiguration
@EnableAutoConfiguration
class InboxTestApplication {

    /** No actuator here: a plain registry, so tests can read the inbox counters. */
    @Bean
    SimpleMeterRegistry meterRegistry() {
        return new SimpleMeterRegistry();
    }

    /** The canonical DDL, exactly as services copy it. */
    @Bean
    InitializingBean inboxSchema(DataSource dataSource) {
        return () ->
                new ResourceDatabasePopulator(
                                new ClassPathResource("paystream-inbox/mysql/inbox.sql"))
                        .execute(dataSource);
    }
}
