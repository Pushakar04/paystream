package com.paystream.authorization.acquirer;

import static org.assertj.core.api.Assertions.assertThat;

import com.paystream.authorization.acquirer.AcquirerOutcome.Approved;
import com.paystream.authorization.acquirer.AcquirerOutcome.Declined;
import com.paystream.authorization.acquirer.AcquirerOutcome.Failed;
import com.paystream.authorization.acquirer.AcquirerOutcome.NotFound;
import com.paystream.authorization.acquirer.AcquirerOutcome.Unknown;
import com.paystream.events.authorization.AcquirerOperation;
import com.paystream.events.authorization.OperationFailureCode;
import com.paystream.events.authorization.UnknownOutcomeReason;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Phase 11 (design §2.2-§2.5): the breakers, the inquiry bulkhead and the connect retry, against a
 * real HTTP server on a real socket. What the breaker counts as a failure is the point (P11-3): a
 * bank that says "no" is a working bank.
 */
class AcquirerResilienceTest {

    private static final String ID = "pay_01JG7A00000000000000000001:authorize:1";
    private static final String APPROVED =
            ("{\"request_id\":\"%s\",\"status\":\"APPROVED\",\"amount\":100,\"currency\":\"INR\","
                            + "\"authorization_code\":\"A1B2C3\",\"acquirer_reference\":\"acq_1\","
                            + "\"card\":{\"brand\":\"visa\",\"last4\":\"4242\"}}")
                    .formatted(ID);

    /** Production's shape, with a test's open-for: window 20, minimum 10, 50 %, slow 1.5 s. */
    static ResilienceProperties settings(Duration openFor) {
        ResilienceProperties.Breaker b =
                new ResilienceProperties.Breaker(
                        20, 10, 50, Duration.ofMillis(1500), 80, openFor, 5);
        return new ResilienceProperties(b, b, 2, 1);
    }

    private HttpServer server;
    private final ExecutorService serverThreads = Executors.newFixedThreadPool(8);
    private final AtomicInteger hits = new AtomicInteger();
    private volatile Responder operations = exchange -> send(exchange, 200, APPROVED);
    private volatile Responder status =
            exchange ->
                    send(exchange, 404, "{\"request_id\":\"" + ID + "\",\"status\":\"NOT_FOUND\"}");
    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();

    interface Responder {
        void respond(HttpExchange exchange) throws Exception;
    }

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(serverThreads); // the bulkhead test needs calls in parallel
        server.createContext(
                "/",
                exchange -> {
                    hits.incrementAndGet();
                    exchange.getRequestBody().readAllBytes();
                    try {
                        (exchange.getRequestURI().getPath().startsWith("/status")
                                        ? status
                                        : operations)
                                .respond(exchange);
                    } catch (Exception e) {
                        // the client gave up
                    } finally {
                        exchange.close();
                    }
                });
        server.start();
    }

    @AfterEach
    void stop() {
        server.stop(0);
        serverThreads.shutdownNow();
    }

    @Test
    void tenFailuresOutOfTenOpenTheBreakerThenNothingIsSent() {
        Fixture f = fixture(Duration.ofSeconds(30));
        operations = exchange -> send(exchange, 500, "{}");

        for (int i = 0; i < 10; i++) {
            assertThat(f.authorize()).isEqualTo(new Unknown(UnknownOutcomeReason.ACQUIRER_5XX));
        }
        assertThat(f.resilience.operations().getState()).isEqualTo(CircuitBreaker.State.OPEN);
        int before = hits.get();

        // open: "never sent", so FAILED acquirer_unreachable, and the bank sees nothing
        assertThat(f.authorize()).isEqualTo(new Failed(OperationFailureCode.ACQUIRER_UNREACHABLE));
        assertThat(hits.get()).isEqualTo(before);
        assertThat(calls("authorize", "short_circuited")).isEqualTo(1);
    }

    /** P11-3: declines and refusals are answers from a working bank. */
    @Test
    void declinesAndRefusalsNeverOpenIt() {
        Fixture f = fixture(Duration.ofSeconds(30));
        operations =
                exchange ->
                        send(
                                exchange,
                                200,
                                "{\"request_id\":\"%s\",\"status\":\"DECLINED\",\"decline_code\":\"insufficient_funds\"}"
                                        .formatted(ID));
        for (int i = 0; i < 10; i++) {
            assertThat(f.authorize()).isInstanceOf(Declined.class);
        }
        operations = exchange -> send(exchange, 400, "{\"error\":\"bad_request\"}");
        for (int i = 0; i < 10; i++) {
            assertThat(f.authorize())
                    .isEqualTo(new Failed(OperationFailureCode.ACQUIRER_REJECTED_REQUEST));
        }

        assertThat(f.resilience.operations().getState()).isEqualTo(CircuitBreaker.State.CLOSED);
        assertThat(f.resilience.operations().getMetrics().getNumberOfFailedCalls()).isZero();
    }

    /** 429 is a refusal (FAILED, nothing done) and also "slow down": it counts. */
    @Test
    void tooManyRequestsCounts() {
        Fixture f = fixture(Duration.ofSeconds(30));
        operations = exchange -> send(exchange, 429, "{}");

        for (int i = 0; i < 10; i++) {
            assertThat(f.authorize())
                    .isEqualTo(new Failed(OperationFailureCode.ACQUIRER_REJECTED_REQUEST));
        }

        assertThat(f.resilience.operations().getState()).isEqualTo(CircuitBreaker.State.OPEN);
    }

    @Test
    void mostlySlowAnswersOpenItToo() {
        Fixture f = fixture(Duration.ofSeconds(30), Duration.ofMillis(100));
        operations =
                exchange -> {
                    Thread.sleep(150);
                    send(exchange, 200, APPROVED);
                };

        for (int i = 0; i < 10; i++) {
            assertThat(f.authorize()).isInstanceOf(Approved.class); // slow, but approved
        }

        assertThat(f.resilience.operations().getState()).isEqualTo(CircuitBreaker.State.OPEN);
    }

    /** P11-2: a broken status API opens the status breaker only. */
    @Test
    void aBrokenStatusApiDoesNotStopAuthorizations() {
        Fixture f = fixture(Duration.ofSeconds(30));
        status = exchange -> send(exchange, 503, "{}");

        for (int i = 0; i < 10; i++) {
            assertThat(f.status()).isEqualTo(new Unknown(UnknownOutcomeReason.ACQUIRER_5XX));
        }

        assertThat(f.resilience.status().getState()).isEqualTo(CircuitBreaker.State.OPEN);
        assertThat(f.resilience.operations().getState()).isEqualTo(CircuitBreaker.State.CLOSED);
        assertThat(f.authorize()).isInstanceOf(Approved.class);
        // open: an inquiry is "still unknown", never FAILED
        assertThat(f.status()).isEqualTo(new Unknown(UnknownOutcomeReason.ACQUIRER_UNREACHABLE));
    }

    @Test
    void afterOpenForProbesGoThroughAndSuccessesCloseIt() throws InterruptedException {
        Fixture f = fixture(Duration.ofMillis(200));
        operations = exchange -> send(exchange, 500, "{}");
        for (int i = 0; i < 10; i++) {
            f.authorize();
        }
        assertThat(f.resilience.operations().getState()).isEqualTo(CircuitBreaker.State.OPEN);

        operations = exchange -> send(exchange, 200, APPROVED); // the bank is back
        Thread.sleep(250);
        for (int i = 0; i < 5; i++) { // the 5 half-open probes
            assertThat(f.authorize()).isInstanceOf(Approved.class);
        }

        assertThat(f.resilience.operations().getState()).isEqualTo(CircuitBreaker.State.CLOSED);
    }

    @Test
    void aFailedProbeOpensItAgain() throws InterruptedException {
        Fixture f = fixture(Duration.ofMillis(200));
        operations = exchange -> send(exchange, 500, "{}");
        for (int i = 0; i < 10; i++) {
            f.authorize();
        }
        Thread.sleep(250);

        for (int i = 0; i < 5; i++) { // still broken
            f.authorize();
        }

        assertThat(f.resilience.operations().getState()).isEqualTo(CircuitBreaker.State.OPEN);
    }

    /** P11-6: nothing was sent, so one more try; inquiries are never retried in the call. */
    @Test
    void aRefusedConnectionIsTriedOnceMoreForOperationsOnly() throws IOException {
        Fixture f = fixture(Duration.ofSeconds(30), URI.create("http://127.0.0.1:" + closedPort()));

        assertThat(f.authorize()).isEqualTo(new Failed(OperationFailureCode.ACQUIRER_UNREACHABLE));
        assertThat(
                        meters.counter(
                                        "paystream.acquirer.connect_retries",
                                        "operation",
                                        "authorize")
                                .count())
                .isEqualTo(1);
        assertThat(f.resilience.operations().getMetrics().getNumberOfFailedCalls()).isEqualTo(2);

        assertThat(f.status()).isEqualTo(new Unknown(UnknownOutcomeReason.ACQUIRER_UNREACHABLE));
        assertThat(f.resilience.status().getMetrics().getNumberOfFailedCalls()).isEqualTo(1);
    }

    @Test
    void anOpenBreakerIsNotRetried() {
        Fixture f = fixture(Duration.ofSeconds(30));
        f.resilience.operations().transitionToOpenState();

        f.authorize();

        assertThat(meters.find("paystream.acquirer.connect_retries").counter()).isNull();
    }

    /**
     * P11-5: two inquiries hang at the bank; the third answers "unknown" at once instead of taking
     * another consumer thread, and an authorization still goes through.
     */
    @Test
    void theInquiryBulkheadKeepsThreadsForOperations() throws Exception {
        Fixture f = fixture(Duration.ofSeconds(30));
        CountDownLatch arrived = new CountDownLatch(2);
        CountDownLatch release = new CountDownLatch(1);
        status =
                exchange -> {
                    arrived.countDown();
                    release.await(5, TimeUnit.SECONDS);
                    send(exchange, 404, "{\"request_id\":\"" + ID + "\",\"status\":\"NOT_FOUND\"}");
                };
        List<CompletableFuture<AcquirerOutcome>> hanging =
                IntStream.range(0, 2)
                        .mapToObj(i -> CompletableFuture.supplyAsync(f::status))
                        .toList();
        assertThat(arrived.await(5, TimeUnit.SECONDS)).isTrue();

        long start = System.nanoTime();
        AcquirerOutcome third = f.status();
        long tookMs = (System.nanoTime() - start) / 1_000_000;

        assertThat(third).isEqualTo(new Unknown(UnknownOutcomeReason.ACQUIRER_UNREACHABLE));
        assertThat(tookMs).isLessThan(100);
        assertThat(calls("status", "bulkhead_full")).isEqualTo(1);
        assertThat(f.authorize()).isInstanceOf(Approved.class);

        release.countDown();
        for (CompletableFuture<AcquirerOutcome> h : hanging) {
            assertThat(h.get(5, TimeUnit.SECONDS)).isInstanceOf(NotFound.class);
        }
        assertThat(f.status()).isInstanceOf(NotFound.class); // permits given back
    }

    @Test
    void isFailureTable() {
        assertThat(AcquirerResilience.isFailure(new Unknown(UnknownOutcomeReason.TIMEOUT), 0))
                .isTrue();
        assertThat(
                        AcquirerResilience.isFailure(
                                new Unknown(UnknownOutcomeReason.INVALID_RESPONSE), 200))
                .isTrue();
        assertThat(
                        AcquirerResilience.isFailure(
                                new Failed(OperationFailureCode.ACQUIRER_UNREACHABLE), 0))
                .isTrue();
        assertThat(
                        AcquirerResilience.isFailure(
                                new Failed(OperationFailureCode.ACQUIRER_REJECTED_REQUEST), 400))
                .isFalse();
        assertThat(
                        AcquirerResilience.isFailure(
                                new Failed(OperationFailureCode.ACQUIRER_REJECTED_REQUEST), 429))
                .isTrue();
        assertThat(AcquirerResilience.isFailure(new Declined("do_not_honor"), 200)).isFalse();
        assertThat(AcquirerResilience.isFailure(new NotFound(), 404)).isFalse();
    }

    // --- support
    // ----------------------------------------------------------------------------------

    private record Fixture(AcquirerClient client, AcquirerResilience resilience) {
        AcquirerOutcome authorize() {
            return client.authorize(ID, 100, "INR", "tok_visa");
        }

        AcquirerOutcome status() {
            return client.status(AcquirerOperation.AUTHORIZE, ID);
        }
    }

    private Fixture fixture(Duration openFor) {
        return fixture(openFor, Duration.ofMillis(1500), baseUrl());
    }

    private Fixture fixture(Duration openFor, Duration slowCall) {
        return fixture(openFor, slowCall, baseUrl());
    }

    private Fixture fixture(Duration openFor, URI baseUrl) {
        return fixture(openFor, Duration.ofMillis(1500), baseUrl);
    }

    private Fixture fixture(Duration openFor, Duration slowCall, URI baseUrl) {
        ResilienceProperties.Breaker b =
                new ResilienceProperties.Breaker(20, 10, 50, slowCall, 80, openFor, 5);
        AcquirerResilience resilience =
                AcquirerResilience.of(new ResilienceProperties(b, b, 2, 1), meters);
        AcquirerClient client =
                new AcquirerClient(
                        new AcquirerProperties(
                                baseUrl,
                                "unit-test-key",
                                Duration.ofMillis(500),
                                Duration.ofSeconds(1),
                                Duration.ofSeconds(3)),
                        resilience,
                        meters);
        return new Fixture(client, resilience);
    }

    private URI baseUrl() {
        return URI.create("http://127.0.0.1:" + server.getAddress().getPort());
    }

    private double calls(String operation, String outcome) {
        return meters.counter(
                        "paystream.acquirer.calls", "operation", operation, "outcome", outcome)
                .count();
    }

    private static void send(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
    }

    private static int closedPort() throws IOException {
        try (ServerSocket s = new ServerSocket(0)) {
            return s.getLocalPort();
        }
    }
}
