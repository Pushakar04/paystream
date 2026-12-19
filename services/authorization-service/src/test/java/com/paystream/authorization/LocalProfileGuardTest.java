package com.paystream.authorization;

import com.paystream.test.config.LocalProfileCheck;
import org.junit.jupiter.api.Test;

/** F13-g: this service's application-local.yml runs only against loopback (phase-13 §2.5). */
class LocalProfileGuardTest {

    @Test
    void theLaptopConfigurationPasses() {
        LocalProfileCheck.assertLaptopConfigurationPasses(AuthorizationServiceApplication.class);
    }

    @Test
    void aRemoteDbHostIsRefused() {
        LocalProfileCheck.assertRemoteHostIsRefused(
                AuthorizationServiceApplication.class,
                "DB_HOST",
                "db.internal",
                "spring.datasource.url",
                "db.internal");
    }

    @Test
    void aRemoteAcquirerUrlIsRefused() {
        LocalProfileCheck.assertRemoteHostIsRefused(
                AuthorizationServiceApplication.class,
                "ACQUIRER_URL",
                "https://acquirer.example.net",
                "paystream.acquirer.base-url",
                "acquirer.example.net");
    }
}
