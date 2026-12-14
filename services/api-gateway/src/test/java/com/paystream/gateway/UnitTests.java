package com.paystream.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import com.paystream.gateway.auth.CachedKey;
import com.paystream.gateway.auth.Identity;
import com.paystream.gateway.config.GatewayProperties.RateLimitPolicy;
import java.net.ConnectException;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

class UnitTests {

    @Nested
    class RateLimitPolicies {
        @Test
        void fivePerMinuteIsAFractionalRefillRate() {
            RateLimitPolicy p = new RateLimitPolicy(10, 5, Duration.ofMinutes(1));
            assertThat(p.refillPerSecond())
                    .isCloseTo(5.0 / 60, org.assertj.core.data.Offset.offset(1e-9));
        }

        @Test
        void twentyPerSecond() {
            assertThat(new RateLimitPolicy(40, 20, Duration.ofSeconds(1)).refillPerSecond())
                    .isEqualTo(20.0);
        }
    }

    @Nested
    class Identities {
        @Test
        void rateLimitKeyIsIpUserOrMerchant() {
            assertThat(Identity.anonymous("203.0.113.7").rateLimitKey())
                    .isEqualTo("ip:203.0.113.7");
            assertThat(
                            new Identity(
                                            Identity.Type.USER,
                                            "usr_1",
                                            "mer_1",
                                            List.of("OWNER"),
                                            null,
                                            "x")
                                    .rateLimitKey())
                    .isEqualTo("usr:usr_1");
            // All keys of one merchant share one bucket.
            assertThat(
                            new Identity(
                                            Identity.Type.API_KEY,
                                            "key_1",
                                            "mer_1",
                                            List.of(),
                                            "test",
                                            "x")
                                    .rateLimitKey())
                    .isEqualTo("mer:mer_1");
        }
    }

    @Nested
    class CachedKeys {
        @Test
        void expiringKeyIsUsableOnlyBeforeItsExpiry() {
            Instant now = Instant.parse("2026-12-14T10:00:00Z");
            CachedKey.Valid rotated =
                    new CachedKey.Valid("P", "key_1", "mer_1", "test", now.plusSeconds(1));
            assertThat(rotated.isUsable(now)).isTrue();
            assertThat(rotated.isUsable(now.plusSeconds(1))).isFalse();
            assertThat(new CachedKey.Valid("P", "key_1", "mer_1", "test", null).isUsable(now))
                    .isTrue();
        }
    }

    @Nested
    class Headers {
        @Test
        void spoofableHeaders() {
            assertThat(
                            com.paystream.gateway.edge.HeaderSanitizingWebFilterAccess.isSpoofable(
                                    "X-Paystream-Merchant-Id"))
                    .isTrue();
            assertThat(
                            com.paystream.gateway.edge.HeaderSanitizingWebFilterAccess.isSpoofable(
                                    "x-forwarded-for"))
                    .isTrue();
            assertThat(
                            com.paystream.gateway.edge.HeaderSanitizingWebFilterAccess.isSpoofable(
                                    "Forwarded"))
                    .isTrue();
            assertThat(
                            com.paystream.gateway.edge.HeaderSanitizingWebFilterAccess.isSpoofable(
                                    "Authorization"))
                    .isFalse();
            assertThat(
                            com.paystream.gateway.edge.HeaderSanitizingWebFilterAccess.isSpoofable(
                                    "Idempotency-Key"))
                    .isFalse();
        }

        @Test
        void upstreamFailuresMapTo503() {
            assertThat(
                            com.paystream.gateway.edge.HeaderSanitizingWebFilterAccess
                                    .upstreamUnavailable(
                                            new RuntimeException(new ConnectException("refused"))))
                    .isTrue();
            assertThat(
                            com.paystream.gateway.edge.HeaderSanitizingWebFilterAccess
                                    .upstreamUnavailable(
                                            new ResponseStatusException(
                                                    HttpStatus.GATEWAY_TIMEOUT)))
                    .isTrue();
            assertThat(
                            com.paystream.gateway.edge.HeaderSanitizingWebFilterAccess
                                    .upstreamUnavailable(new IllegalStateException("bug")))
                    .isFalse();
        }
    }
}
