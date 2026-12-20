package com.paystream.simulator.acquirer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The simulator over real HTTP, with a client read timeout like authorization-service's (§3, test
 * plan "IT (simulator)").
 */
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "simulator.latency-min=0ms",
            "simulator.latency-max=0ms",
            "simulator.slow-delay=1500ms"
        })
class AcquirerSimulatorIT {

    /**
     * Made up per run, so no key-like literal lives in the source (and secret scanning stays
     * quiet).
     */
    private static final String KEY = "it-" + java.util.UUID.randomUUID();

    @org.springframework.test.context.DynamicPropertySource
    static void apiKey(org.springframework.test.context.DynamicPropertyRegistry registry) {
        registry.add("simulator.api-key", () -> KEY);
        registry.add("simulator.files-dir", () -> FILES.toString());
    }

    /** The activity files of this run (Phase 9c). */
    private static final java.nio.file.Path FILES = tempDir();

    private static java.nio.file.Path tempDir() {
        try {
            return java.nio.file.Files.createTempDirectory("acquirer-files");
        } catch (java.io.IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private static final Duration READ_TIMEOUT = Duration.ofMillis(500);

    @LocalServerPort int port;

    private final HttpClient http = HttpClient.newHttpClient();
    private final JsonMapper json = JsonMapper.builder().build();

    @BeforeEach
    void reset() throws Exception {
        assertThat(send("POST", "/_sim/reset", null, KEY).statusCode()).isEqualTo(204);
    }

    @Test
    void withoutTheApiKeyEverythingIsRefusedButHealth() throws Exception {
        assertThat(send("POST", "/authorize", authorize("r1", "tok_visa"), null).statusCode())
                .isEqualTo(401);
        assertThat(send("GET", "/status/r1", null, KEY + "-wrong").statusCode()).isEqualTo(401);
        assertThat(send("GET", "/actuator/health", null, null).statusCode()).isEqualTo(200);
    }

    @Test
    void approveThenTheSameRequestAgainGivesTheSameAuthorization() throws Exception {
        var first =
                send("POST", "/authorize", authorize("pay_1:authorize:1", "tok_mastercard"), KEY);
        var again =
                send("POST", "/authorize", authorize("pay_1:authorize:1", "tok_mastercard"), KEY);

        JsonNode body = json.readTree(first.body());
        assertThat(first.statusCode()).isEqualTo(200);
        assertThat(body.path("status").asString()).isEqualTo("APPROVED");
        assertThat(body.path("card").path("last4").asString()).isEqualTo("4444");
        assertThat(body.path("authorization_code").asString()).matches("[A-Z0-9]{6}");
        assertThat(body.has("decline_code")).isFalse(); // nulls are left out
        assertThat(json.readTree(again.body())).isEqualTo(body);
        assertThat(calls("pay_1:authorize:1")).isEqualTo(2);
    }

    @Test
    void declineAndConflict() throws Exception {
        var declined = send("POST", "/authorize", authorize("r1", "tok_decline_do_not_honor"), KEY);
        var reused = send("POST", "/authorize", authorize("r1", "tok_visa"), KEY);

        assertThat(json.readTree(declined.body()).path("decline_code").asString())
                .isEqualTo("do_not_honor");
        assertThat(reused.statusCode()).isEqualTo(409);
    }

    /**
     * The double-charge timeline of §1.1: the bank approves, the caller times out. The inquiry
     * finds the approval, so nobody needs to (or may) POST again.
     */
    @Test
    void timeoutThenSuccessIsApprovedBeforeTheAnswerAndTheInquiryFindsIt() throws Exception {
        assertThatThrownBy(() ->
                        send(
                                "POST",
                                "/authorize",
                                authorize("r1", "tok_timeout_then_success"),
                                KEY,
                                READ_TIMEOUT))
                .isInstanceOf(HttpTimeoutException.class);

        var status = send("GET", "/status/r1", null, KEY);
        assertThat(status.statusCode()).isEqualTo(200);
        assertThat(json.readTree(status.body()).path("status").asString()).isEqualTo("APPROVED");
        assertThat(calls("r1")).isEqualTo(1);
    }

    @Test
    void timeoutNotProcessedLeavesNothingToFind() throws Exception {
        assertThatThrownBy(() ->
                        send(
                                "POST",
                                "/authorize",
                                authorize("r1", "tok_timeout_not_processed"),
                                KEY,
                                READ_TIMEOUT))
                .isInstanceOf(HttpTimeoutException.class);

        var status = send("GET", "/status/r1", null, KEY);
        assertThat(status.statusCode()).isEqualTo(404);
        assertThat(json.readTree(status.body()).path("status").asString()).isEqualTo("NOT_FOUND");
    }

    @Test
    void errorAfterProcessingAnswers500ButTheAuthorizationExists() throws Exception {
        var r = send("POST", "/authorize", authorize("r1", "tok_error_after_processing"), KEY);

        assertThat(r.statusCode()).isEqualTo(500);
        assertThat(
                        json.readTree(send("GET", "/status/r1", null, KEY).body())
                                .path("status")
                                .asString())
                .isEqualTo("APPROVED");
    }

    @Test
    void captureAndVoid() throws Exception {
        send("POST", "/authorize", authorize("a1", "tok_visa"), KEY);
        send("POST", "/authorize", authorize("a2", "tok_void_unavailable_once"), KEY);

        var captured = send("POST", "/capture", capture("c1", "a1", 600), KEY);
        var unavailable = send("POST", "/void", voidBody("v1", "a2"), KEY);
        var voided = send("POST", "/void", voidBody("v1", "a2"), KEY);

        assertThat(json.readTree(captured.body()).path("status").asString()).isEqualTo("CAPTURED");
        assertThat(json.readTree(captured.body()).path("amount").asLong()).isEqualTo(600);
        assertThat(unavailable.statusCode()).isEqualTo(503);
        assertThat(json.readTree(voided.body()).path("status").asString()).isEqualTo("VOIDED");
    }

    @Test
    void refundOverHttpAndItsInquiry() throws Exception {
        send("POST", "/authorize", authorize("a1", "tok_visa"), KEY);
        send("POST", "/capture", capture("c1", "a1", 600), KEY);

        var refunded =
                send(
                        "POST",
                        "/refund",
                        "{\"request_id\":\"r1\",\"capture_request_id\":\"c1\",\"amount\":400,\"currency\":\"INR\"}",
                        KEY);
        var tooMuch =
                send(
                        "POST",
                        "/refund",
                        "{\"request_id\":\"r2\",\"capture_request_id\":\"c1\",\"amount\":201,\"currency\":\"INR\"}",
                        KEY);

        assertThat(refunded.statusCode()).isEqualTo(200);
        assertThat(json.readTree(refunded.body()).path("operation").asString()).isEqualTo("REFUND");
        assertThat(json.readTree(refunded.body()).path("status").asString()).isEqualTo("REFUNDED");
        assertThat(json.readTree(tooMuch.body()).path("decline_code").asString())
                .isEqualTo("refund_exceeds_captured");
        assertThat(
                        json.readTree(send("GET", "/status/r1", null, KEY).body())
                                .path("status")
                                .asString())
                .isEqualTo("REFUNDED");
        assertThat(
                        send(
                                        "POST",
                                        "/refund",
                                        "{\"request_id\":\"r3\",\"capture_request_id\":\"c1\",\"amount\":0,\"currency\":\"INR\"}",
                                        KEY)
                                .statusCode())
                .isEqualTo(400);
    }

    /** Phase 9 §2.7: every recorded operation is in the day's file once the day is closed. */
    @Test
    void theDaysActivityFileListsEveryRecordedOperation() throws Exception {
        send("POST", "/authorize", authorize("pay_f:authorize:1", "tok_visa"), KEY);
        send("POST", "/capture", capture("pay_f:capture:1", "pay_f:authorize:1", 700), KEY);
        send("POST", "/authorize", authorize("pay_g:authorize:1", "tok_decline_do_not_honor"), KEY);

        var closed = send("POST", "/_sim/files/close", null, KEY);

        assertThat(closed.statusCode()).isEqualTo(200);
        String name = json.readTree(closed.body()).path("file").asString();
        List<String> lines = java.nio.file.Files.readAllLines(FILES.resolve(name));
        assertThat(lines).hasSize(5);
        assertThat(lines.get(1)).startsWith("pay_f:authorize:1,authorize,APPROVED,1000,INR,acq_");
        assertThat(lines.get(2)).startsWith("pay_f:capture:1,capture,SUCCEEDED,700,INR,acq_");
        assertThat(lines.get(3)).startsWith("pay_g:authorize:1,authorize,DECLINED,,");
        assertThat(lines.getLast()).isEqualTo("TRAILER,3,1700");
        assertThat(send("POST", "/_sim/files/close?date=2026-13-01", null, KEY).statusCode())
                .isEqualTo(400);
    }

    /** Phase 9 §6.3: with the status endpoint down, an inquiry can't find anything out. */
    @Test
    void aStatusOutageMakesInquiriesFail() throws Exception {
        send("POST", "/authorize", authorize("pay_h:authorize:1", "tok_visa"), KEY);

        send("POST", "/_sim/status-outage?enabled=true", null, KEY);
        assertThat(send("GET", "/status/pay_h:authorize:1", null, KEY).statusCode()).isEqualTo(503);

        send("POST", "/_sim/status-outage?enabled=false", null, KEY);
        assertThat(send("GET", "/status/pay_h:authorize:1", null, KEY).statusCode()).isEqualTo(200);
    }

    /**
     * Phase 14 F12: with the bank down, every operation answers 503 before anything is recorded, so
     * a 503 means "not processed" and a retry is safe; the counters show what reached the bank.
     */
    @Test
    void anOutageRejectsEveryOperationAndRecordsNothing() throws Exception {
        send("POST", "/authorize", authorize("pay_o:authorize:1", "tok_visa"), KEY);
        assertThat(outage("{\"enabled\":true}").statusCode()).isEqualTo(200);

        assertThat(
                        send("POST", "/authorize", authorize("pay_p:authorize:1", "tok_visa"), KEY)
                                .statusCode())
                .isEqualTo(503);
        assertThat(
                        send(
                                        "POST",
                                        "/capture",
                                        capture("pay_o:capture:1", "pay_o:authorize:1", 1000),
                                        KEY)
                                .statusCode())
                .isEqualTo(503);
        assertThat(
                        send("POST", "/void", voidBody("pay_o:void:1", "pay_o:authorize:1"), KEY)
                                .statusCode())
                .isEqualTo(503);
        assertThat(
                        send(
                                        "POST",
                                        "/refund",
                                        "{\"request_id\":\"pay_o:refund:1\",\"capture_request_id\":\"pay_o:capture:1\",\"amount\":10,\"currency\":\"INR\"}",
                                        KEY)
                                .statusCode())
                .isEqualTo(503);
        assertThat(send("GET", "/status/pay_o:authorize:1", null, KEY).statusCode()).isEqualTo(503);

        JsonNode stats = json.readTree(send("GET", "/_sim/stats", null, KEY).body());
        assertThat(stats.path("authorize").asInt()).isEqualTo(2);
        assertThat(stats.path("capture").asInt()).isEqualTo(1);
        assertThat(stats.path("void").asInt()).isEqualTo(1);
        assertThat(stats.path("refund").asInt()).isEqualTo(1);
        assertThat(stats.path("status").asInt()).isEqualTo(1);
        assertThat(stats.path("rejected_503").asInt()).isEqualTo(5);

        assertThat(outage("{\"enabled\":false}").statusCode()).isEqualTo(200);
        assertThat(calls("pay_p:authorize:1")).isZero();
        assertThat(send("GET", "/status/pay_p:authorize:1", null, KEY).statusCode()).isEqualTo(404);
        assertThat(send("GET", "/status/pay_o:capture:1", null, KEY).statusCode()).isEqualTo(404);
        assertThat(send("GET", "/status/pay_o:authorize:1", null, KEY).statusCode()).isEqualTo(200);
    }

    @Test
    void resetClearsTheOutageAndTheCounters() throws Exception {
        outage("{\"enabled\":true}");
        send("POST", "/authorize", authorize("pay_q:authorize:1", "tok_visa"), KEY);

        assertThat(send("POST", "/_sim/reset", null, KEY).statusCode()).isEqualTo(204);

        assertThat(
                        send("POST", "/authorize", authorize("pay_q:authorize:1", "tok_visa"), KEY)
                                .statusCode())
                .isEqualTo(200);
        JsonNode stats = json.readTree(send("GET", "/_sim/stats", null, KEY).body());
        assertThat(stats.path("authorize").asInt()).isEqualTo(1);
        assertThat(stats.path("rejected_503").asInt()).isZero();
    }

    @Test
    void theOutageSwitchNeedsTheKeyAndAClearValue() throws Exception {
        assertThat(send("POST", "/_sim/outage", "{\"enabled\":true}", null).statusCode())
                .isEqualTo(401);
        assertThat(send("GET", "/_sim/stats", null, null).statusCode()).isEqualTo(401);
        assertThat(outage("{}").statusCode()).isEqualTo(400);
        assertThat(outage("{\"enabled\":\"yes\"}").statusCode()).isEqualTo(400);
        assertThat(
                        send("POST", "/authorize", authorize("pay_r:authorize:1", "tok_visa"), KEY)
                                .statusCode())
                .isEqualTo(200);
    }

    private java.net.http.HttpResponse<String> outage(String body) throws Exception {
        return send("POST", "/_sim/outage", body, KEY);
    }

    @Test
    void invalidRequestsAre400() throws Exception {
        assertThat(
                        send(
                                        "POST",
                                        "/authorize",
                                        "{\"request_id\":\"r1\",\"amount\":12.5,\"currency\":\"INR\",\"token\":\"tok_visa\"}",
                                        KEY)
                                .statusCode())
                .isEqualTo(400);
        assertThat(
                        send(
                                        "POST",
                                        "/authorize",
                                        "{\"request_id\":\"r1\",\"amount\":\"1000\",\"currency\":\"INR\",\"token\":\"tok_visa\"}",
                                        KEY)
                                .statusCode())
                .isEqualTo(400);
        assertThat(send("POST", "/authorize", authorize("r 1", "tok_visa"), KEY).statusCode())
                .isEqualTo(400);
        assertThat(send("POST", "/authorize", "not json", KEY).statusCode()).isEqualTo(400);
    }

    /** Ten identical requests at once: one authorization, ten identical answers. */
    @Test
    void concurrentDuplicatesGetOneAuthorization() throws Exception {
        List<Callable<String>> calls = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            calls.add(() -> send("POST", "/authorize", authorize("r1", "tok_visa"), KEY).body());
        }
        List<String> bodies = new ArrayList<>();
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            for (Future<String> f : pool.invokeAll(calls)) {
                bodies.add(f.get());
            }
        }

        assertThat(bodies.stream().map(json::readTree).distinct()).hasSize(1);
        assertThat(calls("r1")).isEqualTo(10);
    }

    private int calls(String requestId) throws Exception {
        return json.readTree(send("GET", "/_sim/calls/" + requestId, null, KEY).body())
                .path("calls")
                .asInt();
    }

    private static String authorize(String id, String token) {
        return "{\"request_id\":\"%s\",\"amount\":1000,\"currency\":\"INR\",\"token\":\"%s\"}"
                .formatted(id, token);
    }

    private static String capture(String id, String authId, long amount) {
        return "{\"request_id\":\"%s\",\"authorization_request_id\":\"%s\",\"amount\":%d,\"currency\":\"INR\"}"
                .formatted(id, authId, amount);
    }

    private static String voidBody(String id, String authId) {
        return "{\"request_id\":\"%s\",\"authorization_request_id\":\"%s\"}".formatted(id, authId);
    }

    private HttpResponse<String> send(String method, String path, String body, String key)
            throws Exception {
        return send(method, path, body, key, Duration.ofSeconds(10));
    }

    private HttpResponse<String> send(
            String method, String path, String body, String key, Duration timeout)
            throws Exception {
        var b =
                HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                        .timeout(timeout)
                        .header("Content-Type", "application/json")
                        .method(
                                method,
                                body == null
                                        ? HttpRequest.BodyPublishers.noBody()
                                        : HttpRequest.BodyPublishers.ofString(body));
        if (key != null) {
            b.header(ApiKeyFilter.HEADER, key);
        }
        return http.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }
}
