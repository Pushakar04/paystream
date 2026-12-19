package com.paystream.ledger;

import com.paystream.test.config.LocalProfileCheck;
import org.junit.jupiter.api.Test;

/** F13-g: this service's application-local.yml runs only against loopback (phase-13 §2.5). */
class LocalProfileGuardTest {

    @Test
    void theLaptopConfigurationPasses() {
        LocalProfileCheck.assertLaptopConfigurationPasses(LedgerServiceApplication.class);
    }

    @Test
    void aRemoteDbHostIsRefused() {
        LocalProfileCheck.assertRemoteHostIsRefused(
                LedgerServiceApplication.class,
                "DB_HOST",
                "db.internal",
                "spring.datasource.url",
                "db.internal");
    }

    @Test
    void aRemoteKafkaBootstrapServersIsRefused() {
        LocalProfileCheck.assertRemoteHostIsRefused(
                LedgerServiceApplication.class,
                "KAFKA_BOOTSTRAP_SERVERS",
                "b-1.msk.internal:9094",
                "spring.kafka.bootstrap-servers",
                "b-1.msk.internal");
    }
}
