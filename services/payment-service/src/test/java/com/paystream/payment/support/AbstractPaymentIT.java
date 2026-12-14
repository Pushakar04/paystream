package com.paystream.payment.support;

import com.paystream.common.id.IdPrefix;
import com.paystream.common.id.PublicIds;
import com.paystream.test.containers.MySqlContainerConfig;
import com.paystream.test.containers.RedisContainerConfig;
import com.paystream.test.passport.TestPassports;
import io.micrometer.core.instrument.MeterRegistry;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

/**
 * Base for payment-service integration tests: real MySQL (Testcontainers, READ COMMITTED like
 * production) and Redis, the full HTTP and security stack on a random port, gateway passports from
 * {@link TestPassports}. One shared context: tests never assume an empty database, each uses fresh
 * merchant ids.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import({MySqlContainerConfig.class, RedisContainerConfig.class})
@ActiveProfiles("it")
public abstract class AbstractPaymentIT {

    protected static final ObjectMapper JSON = JsonMapper.builder().build();

    @DynamicPropertySource
    static void passportKey(DynamicPropertyRegistry registry) {
        registry.add("paystream.security.passport.public-jwk", TestPassports::publicJwkJson);
    }

    protected final HttpClient http = HttpClient.newHttpClient();

    @LocalServerPort protected int port;
    @Autowired protected JdbcTemplate jdbc;
    @Autowired protected MeterRegistry meters;

    /** Total of {@code paystream.idempotency.requests} for one outcome so far (compare deltas). */
    protected double outcome(String o) {
        return meters.counter("paystream.idempotency.requests", "outcome", o).count();
    }

    protected int payments(Merchant m) {
        return jdbc.queryForObject(
                "SELECT COUNT(*) FROM payments WHERE merchant_id = ?",
                Integer.class,
                bytes(m.uuid()));
    }

    protected int records(Merchant m) {
        return jdbc.queryForObject(
                "SELECT COUNT(*) FROM idempotency_records WHERE merchant_id = ?",
                Integer.class,
                bytes(m.uuid()));
    }

    public record Response(int status, JsonNode body, HttpResponse<String> raw) {
        public String header(String name) {
            return raw.headers().firstValue(name).orElse(null);
        }

        public String code() {
            return body == null ? null : body.path("code").asString(null);
        }
    }

    /** A merchant with one test and one live API key, plus a dashboard user. */
    public record Merchant(String id, String testKeyId, String liveKeyId, String userId) {
        public static Merchant random() {
            return new Merchant(
                    PublicIds.newId(IdPrefix.MERCHANT),
                    PublicIds.newId(IdPrefix.API_KEY),
                    PublicIds.newId(IdPrefix.API_KEY),
                    PublicIds.newId(IdPrefix.MERCHANT_USER));
        }

        public String testKey() {
            return TestPassports.apiKey(id, testKeyId, "test");
        }

        public String liveKey() {
            return TestPassports.apiKey(id, liveKeyId, "live");
        }

        public String user(String role) {
            return TestPassports.user(id, userId, role);
        }

        public UUID uuid() {
            return PublicIds.decode(IdPrefix.MERCHANT, id);
        }
    }

    /** How MySQL stores a UUID in a BINARY(16) column, for raw JDBC queries. */
    protected static byte[] bytes(UUID u) {
        return ByteBuffer.allocate(16)
                .putLong(u.getMostSignificantBits())
                .putLong(u.getLeastSignificantBits())
                .array();
    }

    protected static UUID paymentUuid(String publicId) {
        return PublicIds.decode(IdPrefix.PAYMENT, publicId);
    }

    /** A valid create body; tests copy it and change one thing. */
    protected static Map<String, Object> paymentBody() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("amount", 125000);
        body.put("currency", "INR");
        body.put("payment_method", Map.of("type", "card", "token", "tok_success"));
        body.put("capture_method", "AUTOMATIC");
        body.put("merchant_reference", "order-78123");
        body.put("description", "2x Running shoes");
        body.put("customer", Map.of("reference", "cust-551"));
        body.put("metadata", Map.of("channel", "web"));
        return body;
    }

    protected static Map<String, Object> with(String key, Object value) {
        Map<String, Object> body = paymentBody();
        body.put(key, value);
        return body;
    }

    protected Response createPayment(String passport, Object body) {
        return send("POST", "/v1/payments", passport, "idem-" + UUID.randomUUID(), body);
    }

    /** Creates a valid test-mode payment and returns its public id. */
    protected String createdPaymentId(Merchant m) {
        Response r = createPayment(m.testKey(), paymentBody());
        if (r.status() != 201) {
            throw new IllegalStateException("create failed: " + r.raw().body());
        }
        return r.body().path("id").asString();
    }

    protected Response get(String path, String passport) {
        return send("GET", path, passport, null, null);
    }

    protected Response cancel(String paymentId, String passport, Object body) {
        return send(
                "POST",
                "/v1/payments/" + paymentId + "/cancel",
                passport,
                "cancel-" + UUID.randomUUID(),
                body);
    }

    protected Response send(
            String method, String path, String passport, String idempotencyKey, Object body) {
        String raw =
                body == null ? null : body instanceof String s ? s : JSON.writeValueAsString(body);
        return sendRaw(method, path, passport, idempotencyKey, raw);
    }

    protected Response sendRaw(
            String method, String path, String passport, String idempotencyKey, String rawBody) {
        try {
            HttpRequest.Builder b =
                    HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                            .method(
                                    method,
                                    rawBody == null
                                            ? HttpRequest.BodyPublishers.noBody()
                                            : HttpRequest.BodyPublishers.ofString(rawBody));
            if (rawBody != null) {
                b.header("Content-Type", "application/json");
            }
            if (passport != null) {
                b.header("Authorization", "Bearer " + passport);
            }
            if (idempotencyKey != null) {
                b.header("Idempotency-Key", idempotencyKey);
            }
            HttpResponse<String> r = http.send(b.build(), HttpResponse.BodyHandlers.ofString());
            JsonNode parsed = r.body().isBlank() ? null : JSON.readTree(r.body());
            return new Response(r.statusCode(), parsed, r);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** Starts {@code n} copies of {@code request} at the same instant and waits for all. */
    protected static List<Response> parallel(int n, Callable<Response> request) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(n);
        try {
            CountDownLatch start = new CountDownLatch(1);
            List<Future<Response>> futures = new ArrayList<>();
            for (int i = 0; i < n; i++) {
                futures.add(
                        pool.submit(() -> {
                            start.await();
                            return request.call();
                        }));
            }
            start.countDown();
            List<Response> responses = new ArrayList<>();
            for (Future<Response> f : futures) {
                responses.add(f.get());
            }
            return responses;
        } finally {
            pool.shutdownNow();
        }
    }
}
