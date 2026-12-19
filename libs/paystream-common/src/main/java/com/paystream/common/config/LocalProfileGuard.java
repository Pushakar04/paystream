package com.paystream.common.config;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import org.springframework.boot.EnvironmentPostProcessor;
import org.springframework.boot.SpringApplication;
import org.springframework.core.Ordered;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.Profiles;

/**
 * The {@code local} profile only runs against this machine (phase-13 §2.5, P13-6).
 *
 * <p>{@code application-local.yml} is inside every jar, with LOCAL-ONLY passwords, the API-key
 * pepper, the webhook encryption key and the local operator token. Started with {@code local} on a
 * real host and pointed at real infrastructure, a service would quietly use them. So with {@code
 * local} active, every infrastructure address must be loopback ({@code localhost}, {@code
 * 127.0.0.0/8}, {@code ::1}); otherwise startup fails, naming the property, before anything
 * connects.
 *
 * <p>Runs after the config files are loaded (lowest precedence), so it sees the final values,
 * environment variables included. A property that isn't set, or whose placeholder doesn't resolve,
 * is skipped: the service fails on its own for that.
 */
public class LocalProfileGuard implements EnvironmentPostProcessor, Ordered {

    /** Every address a service connects to with credentials or tokens. */
    static final List<String> ADDRESSES =
            List.of(
                    "spring.datasource.url",
                    "spring.flyway.url",
                    "spring.data.redis.host",
                    "spring.data.redis.url",
                    "spring.kafka.bootstrap-servers",
                    "paystream.security.passport.jwk-set-uri",
                    "paystream.gateway.merchant-service-url",
                    "paystream.gateway.payment-service-url",
                    "paystream.gateway.ledger-service-url",
                    "paystream.gateway.notification-service-url",
                    "paystream.gateway.reporting-service-url",
                    "paystream.acquirer.base-url");

    @Override
    public void postProcessEnvironment(
            ConfigurableEnvironment environment, SpringApplication application) {
        if (!environment.acceptsProfiles(Profiles.of("local"))) {
            return;
        }
        List<String> problems = new ArrayList<>();
        for (String property : ADDRESSES) {
            String value;
            try {
                value = environment.getProperty(property);
            } catch (IllegalArgumentException unresolved) {
                continue;
            }
            if (value == null || value.isBlank()) {
                continue;
            }
            for (String host : hosts(value)) {
                if (!isLoopback(host)) {
                    problems.add(property + " points to " + host);
                }
            }
        }
        if (!problems.isEmpty()) {
            throw new IllegalStateException(
                    "Profile 'local' is for this machine only (its LOCAL-ONLY secrets must never"
                            + " reach a real host): "
                            + String.join("; ", problems)
                            + ". Use loopback addresses, or run without the local profile.");
        }
    }

    /** The hosts in a JDBC/HTTP/Redis URL, a host, or a Kafka "host:port,host:port" list. */
    static List<String> hosts(String value) {
        String rest = value.strip();
        int scheme = rest.indexOf("://");
        if (scheme >= 0) {
            rest = rest.substring(scheme + 3);
            int end = indexOfAny(rest, "/?#");
            if (end >= 0) {
                rest = rest.substring(0, end);
            }
        }
        List<String> hosts = new ArrayList<>();
        for (String part : rest.split(",")) {
            String authority = part.strip();
            int at = authority.lastIndexOf('@');
            if (at >= 0) {
                authority = authority.substring(at + 1);
            }
            if (authority.isEmpty()) {
                continue;
            }
            String host;
            if (authority.startsWith("[")) {
                int close = authority.indexOf(']');
                host = close > 0 ? authority.substring(1, close) : authority;
            } else if (authority.indexOf(':') != authority.lastIndexOf(':')) {
                host = authority; // a bare IPv6 address
            } else {
                int colon = authority.indexOf(':');
                host = colon >= 0 ? authority.substring(0, colon) : authority;
            }
            hosts.add(host.toLowerCase(Locale.ROOT));
        }
        return hosts;
    }

    static boolean isLoopback(String host) {
        return host.equals("localhost")
                || host.equals("::1")
                || host.equals("0:0:0:0:0:0:0:1")
                || host.matches("127(\\.\\d{1,3}){3}");
    }

    private static int indexOfAny(String s, String chars) {
        for (int i = 0; i < s.length(); i++) {
            if (chars.indexOf(s.charAt(i)) >= 0) {
                return i;
            }
        }
        return -1;
    }

    @Override
    public int getOrder() {
        return Ordered.LOWEST_PRECEDENCE;
    }
}
