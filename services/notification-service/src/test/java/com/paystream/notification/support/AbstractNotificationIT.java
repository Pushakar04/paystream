package com.paystream.notification.support;

import com.paystream.common.id.IdPrefix;
import com.paystream.common.id.PublicIds;
import com.paystream.events.EventCodec;
import com.paystream.events.EventEnvelope;
import com.paystream.events.TopicSpec;
import com.paystream.events.payment.PaymentCapturedV1;
import com.paystream.events.payment.PaymentStatus;
import com.paystream.notification.delivery.DeliveryScheduler;
import com.paystream.notification.endpoint.AddressResolver;
import com.paystream.notification.messaging.NotificationTopics;
import com.paystream.test.containers.KafkaContainerConfig;
import com.paystream.test.containers.MySqlContainerConfig;
import com.paystream.test.passport.TestPassports;
import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BooleanSupplier;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.serialization.ByteArraySerializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.kafka.KafkaContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The whole service against MySQL and Kafka, HTTP on a random port, gateway passports from {@link
 * TestPassports}. DNS is a table the tests can change ({@link #DNS}), the clock is a {@link
 * MutableClock}, and the scheduler is off: tests drive it with {@link #deliverDue()}.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import({
    MySqlContainerConfig.class,
    KafkaContainerConfig.class,
    AbstractNotificationIT.TestBeans.class
})
@ActiveProfiles("it")
public abstract class AbstractNotificationIT {

    public static final Map<String, String> DEFAULT_DNS =
            Map.of(
                    "hooks.example.com", "93.184.216.34",
                    "other.example.com", "93.184.216.35",
                    "internal.example.com", "10.0.3.7",
                    "metadata.example.com", "169.254.169.254",
                    "localhost", "127.0.0.1");

    /** The fake DNS. A test may change an answer (rebinding) and must restore it. */
    public static final Map<String, String> DNS = new ConcurrentHashMap<>(DEFAULT_DNS);

    protected static final EventCodec CODEC = new EventCodec();
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final HttpClient HTTP = HttpClient.newHttpClient();
    private static KafkaProducer<String, byte[]> producer;

    @LocalServerPort protected int port;
    @Autowired protected JdbcTemplate jdbc;
    @Autowired protected MutableClock clock;
    @Autowired protected DeliveryScheduler scheduler;
    @Autowired protected KafkaContainer kafka;

    @DynamicPropertySource
    static void passportKey(DynamicPropertyRegistry registry) {
        registry.add("paystream.security.passport.public-jwk", TestPassports::publicJwkJson);
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class TestBeans {
        @Bean
        @Primary
        AddressResolver fakeDns() {
            return host -> {
                String ip = DNS.get(host);
                if (ip == null) {
                    if (host.matches("[0-9.]+") || host.contains(":")) {
                        return List.of(InetAddress.getByName(host)); // literal, no lookup
                    }
                    throw new UnknownHostException(host);
                }
                return List.of(InetAddress.getByName(ip));
            };
        }

        @Bean
        MutableClock mutableClock() {
            return new MutableClock();
        }

        @Bean
        @Primary
        Clock testClock(MutableClock clock) {
            return clock;
        }

        /** In production payment-service provisions it; here the test is the producer. */
        @Bean
        NewTopic paymentEventsTopic() {
            TopicSpec s = NotificationTopics.SOURCE;
            return new NewTopic(s.name(), s.partitions(), (short) 1);
        }
    }

    /**
     * Every test starts at wall time with the default DNS, and with no delivery left due by an
     * earlier test (the scheduler claims every due row, whoever created it).
     */
    @BeforeEach
    void resetTheWorld() {
        clock.reset();
        DNS.clear();
        DNS.putAll(DEFAULT_DNS);
        jdbc.update(
                "UPDATE webhook_deliveries SET status = 'DEAD', dead_reason = 'test_reset',"
                        + " next_attempt_at = NULL, lease_until = NULL, completed_at = NOW(6)"
                        + " WHERE status IN ('PENDING', 'IN_FLIGHT')");
    }

    @AfterAll
    static void closeProducer() {
        if (producer != null) {
            producer.close();
            producer = null;
        }
    }

    public record Response(int status, JsonNode body, java.net.http.HttpHeaders headers) {
        public String text(String field) {
            JsonNode n = body.get(field);
            return n == null || n.isNull() ? null : n.asString();
        }
    }

    protected Response call(String method, String path, String passport, Object body) {
        try {
            HttpRequest.Builder b =
                    HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                            .header("Content-Type", "application/json")
                            .method(
                                    method,
                                    body == null
                                            ? HttpRequest.BodyPublishers.noBody()
                                            : HttpRequest.BodyPublishers.ofString(
                                                    body instanceof String s
                                                            ? s
                                                            : JSON.writeValueAsString(body)));
            if (passport != null) {
                b.header("Authorization", "Bearer " + passport);
            }
            HttpResponse<String> r = HTTP.send(b.build(), HttpResponse.BodyHandlers.ofString());
            JsonNode json = r.body().isBlank() ? JSON.createObjectNode() : JSON.readTree(r.body());
            return new Response(r.statusCode(), json, r.headers());
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** One scheduler pass, then waits for its workers. Returns the number claimed. */
    protected int deliverDue() {
        int claimed = scheduler.runOnce();
        try {
            scheduler.awaitIdle(Duration.ofSeconds(30));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(e);
        }
        return claimed;
    }

    /** {@code payment.captured} as payment-service writes it (aggregate version 4). */
    protected static EventEnvelope captured(String merchant, boolean livemode) {
        Instant now = Instant.now().truncatedTo(ChronoUnit.MILLIS);
        String payment = PublicIds.newId(IdPrefix.PAYMENT);
        return EventEnvelope.builder(
                        new PaymentCapturedV1(
                                payment, PaymentStatus.CAPTURED, 125_000, "INR", 125_000, now))
                .aggregateVersion(4)
                .merchantId(merchant)
                .livemode(livemode)
                .occurredAt(now)
                .producer("payment-service")
                .correlationId(PublicIds.newId(IdPrefix.REQUEST))
                .causationId(PublicIds.newId(IdPrefix.EVENT))
                .build();
    }

    protected void publish(EventEnvelope event) {
        try {
            producer()
                    .send(
                            new ProducerRecord<>(
                                    NotificationTopics.SOURCE.name(),
                                    event.aggregateId(),
                                    CODEC.encode(event)))
                    .get();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private KafkaProducer<String, byte[]> producer() {
        if (producer == null) {
            producer =
                    new KafkaProducer<>(
                            Map.of(
                                    ProducerConfig.BOOTSTRAP_SERVERS_CONFIG,
                                    kafka.getBootstrapServers()),
                            new StringSerializer(),
                            new ByteArraySerializer());
        }
        return producer;
    }

    protected static void await(String what, BooleanSupplier condition) {
        long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError(what + ": not within 30 s");
            }
            try {
                Thread.sleep(50);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError(e);
            }
        }
    }
}
