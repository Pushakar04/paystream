package com.paystream.ledger.fault;

import static org.assertj.core.api.Assertions.assertThat;

import com.paystream.common.id.IdPrefix;
import com.paystream.common.id.PublicIds;
import com.paystream.ledger.messaging.LedgerTopics;
import com.paystream.ledger.support.AbstractLedgerKafkaIT;
import com.paystream.test.containers.ContainerImages;
import com.paystream.test.faults.FaultProxy;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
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
 * Phase 11 fault suite, F11-n: the database connection is reset in the middle of the ledger's
 * posting transaction. The record must be retried (the transaction rolled back) and booked exactly
 * once, never parked in the dead-letter topic as if the event were bad.
 */
@Tag("fault")
@ExtendWith(OutputCaptureExtension.class)
class LedgerFaultIT extends AbstractLedgerKafkaIT {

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
        DB = FaultProxy.toHostPort("ledger-mysql", MYSQL.getMappedPort(3306));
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
    void aConnectionResetMidTransactionIsRetriedAndBookedOnce(CapturedOutput output)
            throws Exception {
        double parked =
                meters.counter("paystream.consumer.dlt", "group", LedgerTopics.GROUP).count();
        String merchant = PublicIds.newId(IdPrefix.MERCHANT);
        String payment = PublicIds.newId(IdPrefix.PAYMENT);

        // Warm-up: wait until the consumer has its partitions and has booked one event. Without
        // this the timed reset below races the consumer's start-up (several seconds on a busy CI
        // runner): the reset then hits only idle connections and the test proves nothing.
        String warmUp = PublicIds.newId(IdPrefix.PAYMENT);
        publish(captured(merchant, warmUp, 1_000));
        await("warm-up booked", () -> entriesFor(warmUp) == 1);

        // every round trip 150 ms late: the posting transaction takes about a second
        DB.latency(Duration.ofMillis(150));
        publish(captured(merchant, payment, 125_000));
        Thread.sleep(700); // the consumer is inside the transaction now
        DB.resetPeer();
        Thread.sleep(500);
        DB.heal();

        await("booked", () -> entriesFor(payment) == 1);
        Thread.sleep(2_000); // a duplicate, if any, would show up now
        assertThat(output.getAll())
                .as("the reset really hit a connection in use (else this test proves nothing)")
                .contains("marked as broken");
        assertThat(entriesFor(payment)).isOne();
        assertThat(meters.counter("paystream.consumer.dlt", "group", LedgerTopics.GROUP).count())
                .as("nothing parked: a reset connection is not a bad event")
                .isEqualTo(parked);
    }
}
