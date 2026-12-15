package com.paystream.outbox;

import javax.sql.DataSource;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

/**
 * A bare Spring Boot app with only this library's auto-configuration. The tables come from the
 * canonical DDL file, exactly as services copy it into their migrations.
 */
@SpringBootConfiguration
@EnableAutoConfiguration
class OutboxTestApplication {

    @Bean
    InitializingBean outboxSchema(DataSource dataSource) {
        return () ->
                new ResourceDatabasePopulator(
                                new ClassPathResource("paystream-outbox/mysql/outbox.sql"))
                        .execute(dataSource);
    }
}
