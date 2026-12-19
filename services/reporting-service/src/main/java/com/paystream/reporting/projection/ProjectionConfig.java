package com.paystream.reporting.projection;

import com.paystream.reporting.archive.EventArchive;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;

/** The live read models and the transactional applier in front of them. */
@Configuration(proxyBeanMethods = false)
class ProjectionConfig {

    static final String LIVE_ROWS = "payment_read_model";
    static final String LIVE_STATS = "merchant_stats_15m";

    @Bean
    EventApplier eventApplier(EventArchive archive, JdbcTemplate jdbc) {
        return new EventApplier(archive, new ProjectionStore(jdbc, LIVE_ROWS, LIVE_STATS));
    }
}
