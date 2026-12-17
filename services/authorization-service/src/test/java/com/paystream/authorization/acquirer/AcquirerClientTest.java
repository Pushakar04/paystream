package com.paystream.authorization.acquirer;

import static org.assertj.core.api.Assertions.assertThat;

import com.paystream.authorization.acquirer.AcquirerOutcome.Approved;
import com.paystream.authorization.acquirer.AcquirerOutcome.Failed;
import com.paystream.authorization.acquirer.AcquirerOutcome.NotFound;
import com.paystream.authorization.acquirer.AcquirerOutcome.Unknown;
import com.paystream.events.authorization.AcquirerOperation;
import com.paystream.events.authorization.OperationFailureCode;
import com.paystream.events.authorization.UnknownOutcomeReason;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** The client against real sockets: what each failure looks like on the wire, and its outcome. */
class AcquirerClientTest {

    private static final String ID = "pay_01JG7A00000000000000000001:authorize:1";

    private HttpServer server;
    private final AtomicReference<Responder> responder = new AtomicReference<>();
    private final AtomicReference<String> lastBody = new AtomicReference<>();
    private final AtomicReference<String> lastKey = new AtomicReference<>();
    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();

    interface Responder {
        void respond(HttpExchange exchange) throws Exception;
    }

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(
                "/",
                exchange -> {
                    lastBody.set(
                            new String(
                                    exchange.getRequestBody().readAllBytes(),
                                    StandardCharsets.UTF_8));
                    lastKey.set(exchange.getRequestHeaders().getFirst("X-Api-Key"));
                    try {
                        responder.get().respond(exchange);
                    } catch (Exception e) {
                        // the client gave up: nothing to do
                    } finally {
                        exchange.close();
                    }
                });
        server.start();
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    @Test
    void approvedAndTheRequestCarriesTheKeyAndTheToken() {
        answer(
                200,
                "{\"request_id\":\"%s\",\"status\":\"APPROVED\",\"amount\":125000,\"currency\":\"INR\","
                                .formatted(ID)
                        + "\"authorization_code\":\"A1B2C3\",\"acquirer_reference\":\"acq_1\","
                        + "\"card\":{\"brand\":\"visa\",\"last4\":\"4242\"}}");

        AcquirerOutcome outcome = client().authorize(ID, 125_000, "INR", "tok_visa");

        assertThat(outcome).isInstanceOf(Approved.class);
        assertThat(lastKey.get()).isEqualTo("unit-test-key");
        assertThat(lastBody.get())
                .contains("\"request_id\":\"" + ID + "\"", "\"token\":\"tok_visa\"");
        assertThat(
                        meters.counter(
                                        "paystream.acquirer.calls",
                                        "operation",
                                        "authorize",
                                        "outcome",
                                        "approved")
                                .count())
                .isEqualTo(1);
    }

    @Test
    void aClosedPortIsFailedUnreachableBecauseNothingWasSent() throws IOException {
        AcquirerClient client = client(URI.create("http://127.0.0.1:" + closedPort()));

        assertThat(client.authorize(ID, 100, "INR", "tok_visa"))
                .isEqualTo(new Failed(OperationFailureCode.ACQUIRER_UNREACHABLE));
        assertThat(client.status(AcquirerOperation.AUTHORIZE, ID))
                .isEqualTo(new Unknown(UnknownOutcomeReason.ACQUIRER_UNREACHABLE));
    }

    /** The §1.1 timeline: the request arrived, the answer did not come in time. */
    @Test
    void aSlowAnswerIsUnknownTimeout() {
        responder.set(exchange -> {
            Thread.sleep(1_500);
            send(exchange, 200, "{}");
        });

        assertThat(client().authorize(ID, 100, "INR", "tok_visa"))
                .isEqualTo(new Unknown(UnknownOutcomeReason.TIMEOUT));
    }

    @Test
    void aDroppedConnectionIsUnknown() {
        responder.set(exchange -> exchange.close()); // no status line at all

        assertThat(client().authorize(ID, 100, "INR", "tok_visa")).isInstanceOf(Unknown.class);
    }

    @Test
    void statusCodes() {
        answer(500, "{}");
        assertThat(client().authorize(ID, 100, "INR", "tok_visa"))
                .isEqualTo(new Unknown(UnknownOutcomeReason.ACQUIRER_5XX));
        answer(400, "{\"error\":\"bad_request\"}");
        assertThat(client().authorize(ID, 100, "INR", "tok_visa"))
                .isEqualTo(new Failed(OperationFailureCode.ACQUIRER_REJECTED_REQUEST));
        answer(200, "{oops");
        assertThat(client().authorize(ID, 100, "INR", "tok_visa"))
                .isEqualTo(new Unknown(UnknownOutcomeReason.INVALID_RESPONSE));
        answer(404, "{\"request_id\":\"%s\",\"status\":\"NOT_FOUND\"}".formatted(ID));
        assertThat(client().status(AcquirerOperation.AUTHORIZE, ID)).isEqualTo(new NotFound());
    }

    private void answer(int status, String body) {
        responder.set(exchange -> send(exchange, status, body));
    }

    private static void send(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
    }

    private AcquirerClient client() {
        return client(URI.create("http://127.0.0.1:" + server.getAddress().getPort()));
    }

    private AcquirerClient client(URI baseUrl) {
        return new AcquirerClient(
                new AcquirerProperties(
                        baseUrl,
                        "unit-test-key",
                        Duration.ofMillis(500),
                        Duration.ofSeconds(1),
                        Duration.ofSeconds(3)),
                AcquirerResilience.of(
                        AcquirerResilienceTest.settings(Duration.ofSeconds(30)), meters),
                meters);
    }

    private static int closedPort() throws IOException {
        try (ServerSocket s = new ServerSocket(0)) {
            return s.getLocalPort(); // free once closed: nothing listens there
        }
    }
}
