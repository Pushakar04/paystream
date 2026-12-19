package com.paystream.reporting.it;

import static org.assertj.core.api.Assertions.assertThat;

import com.paystream.reporting.ReportingServiceApplication;
import com.paystream.reporting.ops.ProjectionMaintenance;
import com.paystream.reporting.ops.TableChecksum;
import com.paystream.reporting.projection.ProjectionConfig;
import com.paystream.reporting.support.AbstractReportingIT;
import com.paystream.reporting.support.Workload;
import com.paystream.test.passport.TestPassports;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.context.TestPropertySource;
import org.testcontainers.mysql.MySQLContainer;

/**
 * F12-j (exit criterion): the blueprint's recovery path. A second reporting-service with an empty
 * database and a new consumer group reads both topics from the earliest offset and builds the same
 * read models, byte for byte, as the instance that consumed them live.
 *
 * <p>Its own Spring context (the property below), so Kafka holds only this test's events.
 */
@TestPropertySource(properties = "paystream.test.context=kafka-replay")
class KafkaReplayIT extends AbstractReportingIT {

    @Autowired MySQLContainer mysql;
    @Autowired ProjectionMaintenance maintenance;

    @Test
    void anEmptyDatabaseReplayedFromKafkaMatchesTheLiveOne() {
        Workload w = new Workload(2026, Instant.parse("2026-12-01T00:00:00Z"));
        publish(w.add(120));
        await("live archived", () -> count("SELECT COUNT(*) FROM event_log") == w.eventIds.size());
        assertThat(maintenance.verify().status()).isEqualTo("ok");

        new JdbcTemplate(new DriverManagerDataSource(url(""), "root", mysql.getPassword()))
                .execute("CREATE DATABASE replay_db"); // the test user can't create databases
        try (ConfigurableApplicationContext replay = startReplayInstance()) {
            JdbcTemplate replayDb = replay.getBean(JdbcTemplate.class);
            await(
                    "replayed from Kafka",
                    () ->
                            replayDb.queryForObject("SELECT COUNT(*) FROM event_log", Long.class)
                                    == w.eventIds.size());

            for (String table : List.of(ProjectionConfig.LIVE_ROWS, ProjectionConfig.LIVE_STATS)) {
                TableChecksum.Summary live = TableChecksum.of(jdbc, table);
                TableChecksum.Summary replayed = TableChecksum.of(replayDb, table);
                assertThat(replayed).as(table).isEqualTo(live);
            }
            assertThat(TableChecksum.of(jdbc, ProjectionConfig.LIVE_ROWS).rows())
                    .isEqualTo(w.payments.size());
        }
    }

    private String url(String database) {
        return "jdbc:mysql://%s:%d/%s?sslMode=DISABLED&allowPublicKeyRetrieval=true"
                        .formatted(mysql.getHost(), mysql.getMappedPort(3306), database)
                + "&connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true";
    }

    private ConfigurableApplicationContext startReplayInstance() {
        String url = url("replay_db");
        return new SpringApplicationBuilder(ReportingServiceApplication.class)
                .profiles("it")
                .run(
                        "--server.port=0",
                        "--management.server.port=0",
                        "--spring.datasource.url=" + url,
                        "--spring.datasource.username=root",
                        "--spring.datasource.password=" + mysql.getPassword(), // TEST-ONLY
                        "--spring.flyway.user=root",
                        "--spring.flyway.password=" + mysql.getPassword(),
                        "--KAFKA_BOOTSTRAP_SERVERS=" + kafka.getBootstrapServers(),
                        "--paystream.reporting.consumer.group-id=reporting-replay",
                        "--paystream.security.passport.public-jwk="
                                + TestPassports.publicJwkJson());
    }
}
