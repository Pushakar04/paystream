package com.paystream.authorization.acquirer;

import com.paystream.events.authorization.AcquirerOperation;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.Locale;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * HTTP to the acquirer: five calls (refund since Phase 9b), timeouts only (P7-9; Resilience4j comes
 * in Phase 11). Never throws for anything that happens on the wire: every result is an {@link
 * AcquirerOutcome}.
 *
 * <p>Uses the JDK client on purpose: it reports a connect timeout ({@code
 * HttpConnectTimeoutException}) separately from a response timeout ({@code HttpTimeoutException}),
 * and that difference is exactly "never sent" vs "maybe processed" (§2.5).
 */
public class AcquirerClient {

    private static final Logger log = LoggerFactory.getLogger(AcquirerClient.class);
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final AcquirerProperties properties;
    private final HttpClient http;
    private final MeterRegistry meters;

    public AcquirerClient(AcquirerProperties properties, MeterRegistry meters) {
        this.properties = properties;
        this.meters = meters;
        this.http =
                HttpClient.newBuilder()
                        .version(HttpClient.Version.HTTP_1_1)
                        .connectTimeout(properties.connectTimeout())
                        .followRedirects(HttpClient.Redirect.NEVER)
                        .build();
    }

    /** The token goes to the acquirer and nowhere else: it is never logged. */
    public AcquirerOutcome authorize(String requestId, long amount, String currency, String token) {
        ObjectNode body = JSON.createObjectNode();
        body.put("request_id", requestId).put("amount", amount).put("currency", currency);
        body.put("token", token);
        return post(AcquirerOperation.AUTHORIZE, "/authorize", requestId, body);
    }

    public AcquirerOutcome capture(
            String requestId, String authorizationRequestId, long amount, String currency) {
        ObjectNode body = JSON.createObjectNode();
        body.put("request_id", requestId).put("authorization_request_id", authorizationRequestId);
        body.put("amount", amount).put("currency", currency);
        return post(AcquirerOperation.CAPTURE, "/capture", requestId, body);
    }

    public AcquirerOutcome voidAuthorization(String requestId, String authorizationRequestId) {
        ObjectNode body = JSON.createObjectNode();
        body.put("request_id", requestId).put("authorization_request_id", authorizationRequestId);
        return post(AcquirerOperation.VOID, "/void", requestId, body);
    }

    public AcquirerOutcome refund(
            String requestId, String captureRequestId, long amount, String currency) {
        ObjectNode body = JSON.createObjectNode();
        body.put("request_id", requestId).put("capture_request_id", captureRequestId);
        body.put("amount", amount).put("currency", currency);
        return post(AcquirerOperation.REFUND, "/refund", requestId, body);
    }

    /** The inquiry: read-only at the bank, so it may be called any number of times. */
    public AcquirerOutcome status(AcquirerOperation operation, String requestId) {
        HttpRequest request = request("/status/" + requestId).GET().build();
        return call(operation, requestId, request, true, "status");
    }

    private AcquirerOutcome post(
            AcquirerOperation operation, String path, String requestId, ObjectNode body) {
        HttpRequest request =
                request(path)
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body)))
                        .build();
        return call(operation, requestId, request, false, operation.wireName());
    }

    private HttpRequest.Builder request(String path) {
        return HttpRequest.newBuilder(URI.create(properties.baseUrl() + path))
                .timeout(properties.readTimeout())
                .header("X-Api-Key", properties.apiKey())
                .header("Accept", "application/json");
    }

    private AcquirerOutcome call(
            AcquirerOperation operation,
            String requestId,
            HttpRequest request,
            boolean inquiry,
            String callName) {
        Timer.Sample sample = Timer.start(meters);
        AcquirerOutcome outcome;
        try {
            HttpResponse<String> response =
                    http.send(request, HttpResponse.BodyHandlers.ofString());
            outcome =
                    OutcomeClassifier.fromResponse(
                            operation, requestId, response.statusCode(), response.body(), inquiry);
        } catch (IOException e) {
            outcome = OutcomeClassifier.fromException(e, inquiry);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            // Shutting down mid-call: we can't know what the bank did.
            outcome = OutcomeClassifier.fromException(new IOException("interrupted", e), inquiry);
        }
        String kind = outcome.getClass().getSimpleName().toLowerCase(Locale.ROOT);
        sample.stop(
                meters.timer("paystream.acquirer.latency", "operation", callName, "outcome", kind));
        meters.counter("paystream.acquirer.calls", "operation", callName, "outcome", kind)
                .increment();
        log.info("acquirer {} {} -> {}", callName, requestId, outcome);
        return outcome;
    }
}
