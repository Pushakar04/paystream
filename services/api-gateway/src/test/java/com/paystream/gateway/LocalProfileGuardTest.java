package com.paystream.gateway;

import com.paystream.test.config.LocalProfileCheck;
import org.junit.jupiter.api.Test;

/** F13-g: this service's application-local.yml runs only against loopback (phase-13 §2.5). */
class LocalProfileGuardTest {

    @Test
    void theLaptopConfigurationPasses() {
        LocalProfileCheck.assertLaptopConfigurationPasses(ApiGatewayApplication.class);
    }

    @Test
    void aRemoteRedisHostIsRefused() {
        LocalProfileCheck.assertRemoteHostIsRefused(
                ApiGatewayApplication.class,
                "REDIS_HOST",
                "cache.internal",
                "spring.data.redis.host",
                "cache.internal");
    }

    @Test
    void aRemoteMerchantServiceUrlIsRefused() {
        LocalProfileCheck.assertRemoteHostIsRefused(
                ApiGatewayApplication.class,
                "MERCHANT_SERVICE_URL",
                "http://merchant.internal:8081",
                "paystream.gateway.merchant-service-url",
                "merchant.internal");
    }
}
