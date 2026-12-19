package com.paystream.gateway.it;

import static org.assertj.core.api.Assertions.assertThat;

import com.paystream.common.apikey.ApiKeyFormat;
import com.paystream.common.apikey.ApiKeyMode;
import com.paystream.common.id.IdPrefix;
import com.paystream.common.id.PublicIds;
import com.paystream.gateway.resilience.BackendBreakerFilter;
import com.paystream.gateway.support.StubMerchantService;
import com.paystream.gateway.support.StubMerchantService.KeyInfo;
import com.paystream.test.containers.ContainerImages;
import com.paystream.test.faults.FaultProxy;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.micrometer.core.instrument.MeterRegistry;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Phase 11 fault suite, gateway side (design §8: F11-h, F11-i, F11-k). Redis, the merchant-service
 * stub and the payment-service stub are each reached through their own Toxiproxy proxy, so one can
 * be cut off or slowed while the others keep working.
 */
@Tag("fault")
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "paystream.gateway.breaker.window=10",
            "paystream.gateway.breaker.minimum-calls=5",
            "paystream.gateway.breaker.open-for=1s",
            "paystream.gateway.breaker.half-open-calls=2"
        })
@ActiveProfiles("it")
class GatewayFaultIT {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final StubMerchantService STUB = new StubMerchantService();
    private static final GenericContainer<?> REDIS =
            new GenericContainer<>(ContainerImages.REDIS).withExposedPorts(6379);
    private static final FaultProxy CACHE;
    private static final FaultProxy MERCHANTS;
    private static final FaultProxy PAYMENTS;
    private static final FaultProxy REPORTING;

    static {
        REDIS.start();
        int stubPort = URI.create(STUB.url()).getPort();
        CACHE = FaultProxy.toHostPort("gateway-redis", REDIS.getMappedPort(6379));
        MERCHANTS = FaultProxy.toHostPort("gateway-merchant", stubPort);
        PAYMENTS = FaultProxy.toHostPort("gateway-payment", stubPort);
        REPORTING = FaultProxy.toHostPort("gateway-reporting", stubPort);
    }

    @DynamicPropertySource
    static void wiring(DynamicPropertyRegistry r) {
        r.add("spring.data.redis.host", CACHE::host);
        r.add("spring.data.redis.port", CACHE::port);
        r.add("paystream.gateway.merchant-service-url", MERCHANTS::httpUrl);
        r.add("paystream.gateway.payment-service-url", PAYMENTS::httpUrl);
        r.add("paystream.gateway.ledger-service-url", STUB::url);
        r.add("paystream.gateway.notification-service-url", STUB::url);
        r.add("paystream.gateway.reporting-service-url", REPORTING::httpUrl);
    }

    private final HttpClient http = HttpClient.newHttpClient();

    @LocalServerPort int port;
    @Autowired BackendBreakerFilter breakers;
    @Autowired MeterRegistry meters;

    @BeforeEach
    void start() {
        STUB.reset();
        breakers.reset();
    }

    @AfterEach
    void heal() {
        CACHE.heal();
        MERCHANTS.heal();
        PAYMENTS.heal();
        REPORTING.heal();
    }

    /**
     * F11-h: payment-service unreachable. After a few failures its breaker opens and the gateway
     * answers 503 + Retry-After without trying; the merchant routes are untouched; once
     * payment-service is back, trial calls close the breaker.
     */
    @Test
    void aDownBackendOpensItsOwnBreakerOnly() throws Exception {
        String key = newKey();
        assertThat(send("GET", "/v1/payments/pay_x", key).status()).isEqualTo(200);

        PAYMENTS.down();
        for (int i = 0; i < 5; i++) {
            assertThat(send("GET", "/v1/payments/pay_x", key).status()).isBetween(500, 504);
        }
        CircuitBreaker breaker = breakers.breaker("payments");
        assertThat(breaker.getState()).isEqualTo(CircuitBreaker.State.OPEN);

        long started = System.nanoTime();
        Response fast = send("GET", "/v1/payments/pay_x", key);
        Duration took = Duration.ofNanos(System.nanoTime() - started);
        assertThat(fast.status()).isEqualTo(503);
        assertThat(fast.code()).isEqualTo("SERVICE_UNAVAILABLE");
        assertThat(fast.header("Retry-After")).isEqualTo("1");
        assertThat(took).as("no backend call: answered at once").isLessThan(Duration.ofMillis(500));

        // another backend: unaffected
        assertThat(send("GET", "/v1/api-keys", key).status()).isEqualTo(200);
        assertThat(breakers.breaker("merchant-dashboard").getState())
                .isEqualTo(CircuitBreaker.State.CLOSED);

        PAYMENTS.heal();
        Thread.sleep(1_100); // open-for
        assertThat(send("GET", "/v1/payments/pay_x", key).status()).isEqualTo(200);
        assertThat(send("GET", "/v1/payments/pay_x", key).status()).isEqualTo(200);
        assertThat(breaker.getState()).isEqualTo(CircuitBreaker.State.CLOSED);
    }

    /** F11-i: Redis down. Rate limiting goes on in memory: the 11th login of a 10-burst is 429. */
    /**
     * F12-h: reporting-service down. The list and reports fail fast with 503 once the reporting
     * breaker opens; one payment and creating payments still work, because they never touch it.
     */
    @Test
    void reportingDownFailsOnlyTheListAndReports() throws Exception {
        String key = newKey();
        assertThat(send("GET", "/v1/payments", key).status()).isEqualTo(200);

        REPORTING.down();
        try {
            for (int i = 0; i < 5; i++) {
                assertThat(send("GET", "/v1/payments", key).status()).isBetween(500, 504);
            }
            assertThat(breakers.breaker("reporting").getState())
                    .isEqualTo(CircuitBreaker.State.OPEN);
            Response list = send("GET", "/v1/payments", key);
            assertThat(list.status()).isEqualTo(503);
            assertThat(list.code()).isEqualTo("SERVICE_UNAVAILABLE");
            assertThat(send("GET", "/v1/reports/summary", key).status()).isEqualTo(503);

            assertThat(send("GET", "/v1/payments/pay_x", key).status()).isEqualTo(200);
            assertThat(send("POST", "/v1/payments", key).status()).isEqualTo(200);
            assertThat(breakers.breaker("payments").getState())
                    .isEqualTo(CircuitBreaker.State.CLOSED);
        } finally {
            REPORTING.heal();
        }
    }

    @Test
    void redisDownStillLimits() {
        double fallbacks = fallbacks();
        CACHE.down();

        int allowed = 0;
        Response last = null;
        for (int i = 0; i < 11; i++) {
            last = send("POST", "/v1/auth/login", null);
            if (last.status() == 200) {
                allowed++;
            }
        }

        assertThat(allowed).isEqualTo(10);
        assertThat(last.status()).isEqualTo(429);
        assertThat(last.code()).isEqualTo("RATE_LIMITED");
        assertThat(last.header("Retry-After")).isNotNull();
        assertThat(fallbacks() - fallbacks).isEqualTo(11);
    }

    /**
     * F11-k: merchant-service answers 3 s late. A key verified before keeps working from the cache;
     * a new key gets 503 once the 2 s verify timeout passes, not after 3 s or more.
     */
    @Test
    void slowMerchantServiceCachedKeysWorkNewKeysFailFast() {
        String cached = newKey();
        assertThat(send("GET", "/v1/payments/pay_x", cached).status()).isEqualTo(200);

        MERCHANTS.latency(Duration.ofSeconds(3));
        String uncached = newKey();

        assertThat(send("GET", "/v1/payments/pay_x", cached).status()).isEqualTo(200);
        long started = System.nanoTime();
        Response r = send("GET", "/v1/payments/pay_x", uncached);
        Duration took = Duration.ofNanos(System.nanoTime() - started);

        assertThat(r.status()).isEqualTo(503);
        assertThat(r.code()).isEqualTo("SERVICE_UNAVAILABLE");
        assertThat(took).isBetween(Duration.ofMillis(1_900), Duration.ofMillis(2_900));
    }

    private double fallbacks() {
        return meters.find("paystream.ratelimit.fallback").counters().stream()
                .mapToDouble(c -> c.count())
                .sum();
    }

    private static String newKey() {
        String key = ApiKeyFormat.generate(ApiKeyMode.TEST).plaintext();
        STUB.registerKey(
                key,
                new KeyInfo(
                        PublicIds.newId(IdPrefix.API_KEY),
                        PublicIds.newId(IdPrefix.MERCHANT),
                        "test",
                        null));
        return key;
    }

    record Response(int status, JsonNode body, HttpResponse<String> raw) {
        String header(String name) {
            return raw.headers().firstValue(name).orElse(null);
        }

        String code() {
            return body == null ? null : body.path("code").asString(null);
        }
    }

    private Response send(String method, String path, String bearer) {
        try {
            HttpRequest.Builder b =
                    HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                            .timeout(Duration.ofSeconds(15))
                            .method(
                                    method,
                                    method.equals("GET")
                                            ? HttpRequest.BodyPublishers.noBody()
                                            : HttpRequest.BodyPublishers.ofString("{}"));
            if (!method.equals("GET")) {
                b.header("Content-Type", "application/json");
            }
            if (bearer != null) {
                b.header("Authorization", "Bearer " + bearer);
            }
            HttpResponse<String> raw = http.send(b.build(), HttpResponse.BodyHandlers.ofString());
            JsonNode parsed = raw.body().isBlank() ? null : JSON.readTree(raw.body());
            return new Response(raw.statusCode(), parsed, raw);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
