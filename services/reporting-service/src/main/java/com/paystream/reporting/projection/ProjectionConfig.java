package com.paystream.reporting.projection;

import com.paystream.reporting.archive.EventArchive;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;

/** The live read models and the transactional applier in front of them. */
@Configuration(proxyBeanMethods = false)
public class ProjectionConfig {

    public static final String LIVE_ROWS = "payment_read_model";
    public static final String LIVE_STATS = "merchant_stats_15m";

    @Bean
    EventApplier eventApplier(ProjectionLock lock, EventArchive archive, JdbcTemplate jdbc) {
        return new EventApplier(lock, archive, new ProjectionStore(jdbc, LIVE_ROWS, LIVE_STATS));
    }
}
