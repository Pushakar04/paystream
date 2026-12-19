package com.paystream.payment;

import com.paystream.test.config.LocalProfileCheck;
import org.junit.jupiter.api.Test;

/** F13-g: this service's application-local.yml runs only against loopback (phase-13 §2.5). */
class LocalProfileGuardTest {

    @Test
    void theLaptopConfigurationPasses() {
        LocalProfileCheck.assertLaptopConfigurationPasses(PaymentServiceApplication.class);
    }

    @Test
    void aRemoteDbHostIsRefused() {
        LocalProfileCheck.assertRemoteHostIsRefused(
                PaymentServiceApplication.class,
                "DB_HOST",
                "db.internal",
                "spring.datasource.url",
                "db.internal");
    }

    @Test
    void aRemoteRedisHostIsRefused() {
        LocalProfileCheck.assertRemoteHostIsRefused(
                PaymentServiceApplication.class,
                "REDIS_HOST",
                "cache.internal",
                "spring.data.redis.host",
                "cache.internal");
    }
}
