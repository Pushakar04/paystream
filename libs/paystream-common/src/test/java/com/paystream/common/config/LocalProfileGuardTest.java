package com.paystream.common.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;

/** F13-g: the local profile refuses non-loopback infrastructure (phase-13 §2.5). */
class LocalProfileGuardTest {

    private static final Map<String, Object> LAPTOP =
            Map.of(
                    "spring.datasource.url",
                    "jdbc:mysql://localhost:3307/merchant_db?sslMode=PREFERRED",
                    "spring.data.redis.host",
                    "127.0.0.1",
                    "spring.kafka.bootstrap-servers",
                    "localhost:9092,127.0.0.1:9093",
                    "paystream.security.passport.jwk-set-uri",
                    "http://localhost:8080/.well-known/jwks.json",
                    "paystream.acquirer.base-url",
                    "http://[::1]:8090");

    @Test
    void aLaptopConfigurationStarts() {
        assertThatCode(() -> guard(env("local", LAPTOP))).doesNotThrowAnyException();
    }

    @ParameterizedTest
    @CsvSource(
            delimiter = '|',
            value = {
                "spring.datasource.url | jdbc:mysql://db.internal:3306/merchant_db?sslMode=REQUIRED"
                        + " | db.internal",
                "spring.datasource.url | jdbc:mysql://user:pw@10.0.3.7:3306/x | 10.0.3.7",
                "spring.data.redis.host | cache.prod.example.com | cache.prod.example.com",
                "spring.data.redis.url | rediss://:pw@redis.example.com:6380 | redis.example.com",
                "spring.kafka.bootstrap-servers | localhost:9092,b-1.msk.amazonaws.com:9094 |"
                        + " b-1.msk.amazonaws.com",
                "paystream.security.passport.jwk-set-uri |"
                        + " https://gateway.internal/.well-known/jwks.json | gateway.internal",
                "paystream.gateway.payment-service-url | http://payment:8082 | payment",
                "paystream.acquirer.base-url | https://acquirer.example.net | acquirer.example.net",
                "spring.datasource.url | jdbc:mysql://[2001:db8::1]:3306/x | 2001:db8::1",
            })
    void aNonLoopbackHostStopsStartupNamingTheProperty(String property, String value, String host) {
        Map<String, Object> props = new HashMap<>(LAPTOP);
        props.put(property, value);

        assertThatThrownBy(() -> guard(env("local", props)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Profile 'local' is for this machine only")
                .hasMessageContaining(property + " points to " + host)
                .message()
                .doesNotContain("pw@"); // never echo credentials from a URL
    }

    @Test
    void otherProfilesAreNotChecked() {
        Map<String, Object> props = new HashMap<>(LAPTOP);
        props.put("spring.datasource.url", "jdbc:mysql://db.internal:3306/x");
        assertThatCode(() -> guard(env("it", props))).doesNotThrowAnyException();
        assertThatCode(() -> guard(env(null, props))).doesNotThrowAnyException();
    }

    @Test
    void localPlusAnotherProfileIsStillChecked() {
        Map<String, Object> props = new HashMap<>(LAPTOP);
        props.put("spring.data.redis.host", "redis.internal");
        StandardEnvironment env = env("local", props);
        env.addActiveProfile("debug");
        assertThatThrownBy(() -> guard(env)).hasMessageContaining("redis.internal");
    }

    @Test
    void unsetAndUnresolvablePropertiesAreSkipped() {
        StandardEnvironment env =
                env(
                        "local",
                        Map.of(
                                "spring.datasource.url", "jdbc:mysql://${NO_SUCH_HOST}:3306/x",
                                "spring.data.redis.host", ""));
        assertThatCode(() -> guard(env)).doesNotThrowAnyException();
    }

    @Test
    void everyProblemIsListed() {
        Map<String, Object> props = new HashMap<>(LAPTOP);
        props.put("spring.datasource.url", "jdbc:mysql://db.internal/x");
        props.put("spring.kafka.bootstrap-servers", "k1.internal:9092,k2.internal:9092");
        assertThatThrownBy(() -> guard(env("local", props)))
                .hasMessageContaining("db.internal")
                .hasMessageContaining("k1.internal")
                .hasMessageContaining("k2.internal");
    }

    @ParameterizedTest
    @ValueSource(strings = {"localhost", "127.0.0.1", "127.1.2.3", "::1", "0:0:0:0:0:0:0:1"})
    void loopback(String host) {
        assertThat(LocalProfileGuard.isLoopback(host)).isTrue();
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "localhost.evil.com",
                "127.0.0.1.nip.io",
                "128.0.0.1",
                "0.0.0.0",
                "10.0.0.1",
                "host.docker.internal",
                "mysql"
            })
    void notLoopback(String host) {
        assertThat(LocalProfileGuard.isLoopback(host)).isFalse();
    }

    private static void guard(StandardEnvironment env) {
        new LocalProfileGuard().postProcessEnvironment(env, null);
    }

    private static StandardEnvironment env(String profile, Map<String, Object> props) {
        StandardEnvironment env = new StandardEnvironment();
        env.getPropertySources().addFirst(new MapPropertySource("test", props));
        if (profile != null) {
            env.setActiveProfiles(profile);
        }
        return env;
    }
}
