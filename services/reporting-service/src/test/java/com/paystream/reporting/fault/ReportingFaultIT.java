package com.paystream.reporting.fault;

import static org.assertj.core.api.Assertions.assertThat;

import com.paystream.events.EventEnvelope;
import com.paystream.reporting.messaging.ReportingTopics;
import com.paystream.reporting.projection.PaymentRow;
import com.paystream.reporting.projection.Projector;
import com.paystream.reporting.support.AbstractReportingKafkaIT;
import com.paystream.reporting.support.TestPayment;
import com.paystream.test.containers.ContainerImages;
import com.paystream.test.faults.FaultProxy;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.mysql.MySQLContainer;

/**
 * F12-d: reporting_db's connection is reset while the consumer applies events (as F11-n for the
 * ledger). Every event must still be archived and applied exactly once: the transaction rolls back
 * and the record is retried, never dead-lettered as if it were bad.
 */
@Tag("fault")
@ExtendWith(OutputCaptureExtension.class)
class ReportingFaultIT extends AbstractReportingKafkaIT {

    private static final MySQLContainer MYSQL =
            new MySQLContainer(ContainerImages.MYSQL)
                    .withDatabaseName("paystream_test")
                    .withCommand(
                            "--transaction-isolation=READ-COMMITTED",
                            "--character-set-server=utf8mb4",
                            "--collation-server=utf8mb4_0900_ai_ci",
                            "--default-time-zone=+00:00");
    private static final FaultProxy DB;

    static {
        MYSQL.start();
        DB = FaultProxy.toHostPort("reporting-mysql", MYSQL.getMappedPort(3306));
    }

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry r) {
        r.add(
                "spring.datasource.url",
                () ->
                        "jdbc:mysql://%s:%d/paystream_test?sslMode=DISABLED&allowPublicKeyRetrieval=true"
                                        .formatted(DB.host(), DB.port())
                                + "&connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true");
        r.add("spring.datasource.username", MYSQL::getUsername);
        r.add("spring.datasource.password", MYSQL::getPassword);
    }

    @Autowired MeterRegistry meters;

    @AfterEach
    void heal() {
        DB.heal();
    }

    @Test
    void aConnectionResetWhileApplyingIsRetriedAndAppliedOnce(CapturedOutput output)
            throws Exception {
        double parked =
                meters.counter("paystream.consumer.dlt", "group", ReportingTopics.GROUP).count();
        TestPayment p = new TestPayment(5_000, Instant.parse("2026-12-01T10:00:00Z"));
        List<EventEnvelope> events = p.capturedWithRefunds(100, 2_000);

        // Warm-up: wait until the consumers have their partitions and have applied events. Without
        // this the timed reset below races the consumers' start-up on a busy CI runner and hits
        // only idle connections (seen on CI for the same test in ledger-service).
        TestPayment warmUp = new TestPayment(1_000, Instant.parse("2026-12-01T09:00:00Z"));
        List<EventEnvelope> warmUpEvents = warmUp.capturedWithRefunds(10, 100);
        publish(warmUpEvents);
        await("warm-up applied", () -> archived(warmUp.payment) == warmUpEvents.size());

        // every round trip 150 ms late: each event's transaction takes about a second
        DB.latency(Duration.ofMillis(150));
        publish(events);
        Thread.sleep(1_500); // consumers are inside transactions now
        DB.resetPeer();
        Thread.sleep(500);
        DB.heal();

        await("all applied", () -> archived(p.payment) == events.size());
        Thread.sleep(1_000); // a duplicate, if any, would show up now
        assertThat(output.getAll())
                .as("the reset really hit a connection in use (else this test proves nothing)")
                .contains("marked as broken");
        assertThat(archived(p.payment)).isEqualTo(events.size());
        PaymentRow expected = null;
        for (EventEnvelope e : events) {
            expected = Projector.apply(expected, e);
        }
        assertThat(row(p.payment)).isEqualTo(expected);
        assertThat(
                        sum(
                                "SELECT SUM(captured_amount) + SUM(refunded_amount) +"
                                        + " SUM(fee_amount) FROM merchant_stats_15m"))
                .as("each counter added once (warm-up payment included)")
                .isEqualTo(5_000 + 2_000 + 100 + 1_000 + 100 + 10);
        assertThat(meters.counter("paystream.consumer.dlt", "group", ReportingTopics.GROUP).count())
                .as("nothing parked: a reset connection is not a bad event")
                .isEqualTo(parked);
    }
}
