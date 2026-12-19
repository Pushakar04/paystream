package com.paystream.merchant;

import com.paystream.test.config.LocalProfileCheck;
import org.junit.jupiter.api.Test;

/** F13-g: this service's application-local.yml runs only against loopback (phase-13 §2.5). */
class LocalProfileGuardTest {

    @Test
    void theLaptopConfigurationPasses() {
        LocalProfileCheck.assertLaptopConfigurationPasses(MerchantServiceApplication.class);
    }

    @Test
    void aRemoteDbHostIsRefused() {
        LocalProfileCheck.assertRemoteHostIsRefused(
                MerchantServiceApplication.class,
                "DB_HOST",
                "db.internal",
                "spring.datasource.url",
                "db.internal");
    }

    @Test
    void aRemotePassportJwksUriIsRefused() {
        LocalProfileCheck.assertRemoteHostIsRefused(
                MerchantServiceApplication.class,
                "PASSPORT_JWKS_URI",
                "https://gateway.internal/.well-known/passport-jwks.json",
                "paystream.security.passport.jwk-set-uri",
                "gateway.internal");
    }
}
