package com.paystream.reporting;

import com.paystream.test.config.LocalProfileCheck;
import org.junit.jupiter.api.Test;

/** F13-g: this service's application-local.yml runs only against loopback (phase-13 §2.5). */
class LocalProfileGuardTest {

    @Test
    void theLaptopConfigurationPasses() {
        LocalProfileCheck.assertLaptopConfigurationPasses(ReportingServiceApplication.class);
    }

    @Test
    void aRemoteDbHostIsRefused() {
        LocalProfileCheck.assertRemoteHostIsRefused(
                ReportingServiceApplication.class,
                "DB_HOST",
                "db.internal",
                "spring.datasource.url",
                "db.internal");
    }
}
