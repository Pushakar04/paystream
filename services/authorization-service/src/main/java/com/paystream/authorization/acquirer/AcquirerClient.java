package com.paystream.authorization.acquirer;

import com.paystream.authorization.acquirer.AcquirerOutcome.Failed;
import com.paystream.authorization.acquirer.AcquirerOutcome.Unknown;
import com.paystream.events.authorization.AcquirerOperation;
import com.paystream.events.authorization.OperationFailureCode;
import com.paystream.events.authorization.UnknownOutcomeReason;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.io.IOException;
import java.net.ConnectException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.Locale;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * HTTP to the acquirer: five calls (refund since Phase 9b). Timeouts (P7-9); since Phase 11 a
 * circuit breaker for operations and one for inquiries, a bulkhead for inquiries, and one more try
 * of an operation whose connection was refused ({@link AcquirerResilience}). Never throws for
 * anything that happens on the wire: every result is an {@link AcquirerOutcome}.
 *
 * <p>Uses the JDK client on purpose: it reports a connect timeout ({@code
 * HttpConnectTimeoutException}) separately from a response timeout ({@code HttpTimeoutException}),
 * and that difference is exactly "never sent" vs "maybe processed" (§2.5).
 */
public class AcquirerClient {

    private static final Logger log = LoggerFactory.getLogger(AcquirerClient.class);
    private static final JsonMapper JSON = JsonMapper.builder().build();

    /** What an open breaker stands for: the request was never sent (P11-3). */
    private static final ConnectException SHORT_CIRCUITED =
            new ConnectException("circuit breaker open: not sent");

    private final AcquirerProperties properties;
    private final AcquirerResilience resilience;
    private final HttpClient http;
    private final MeterRegistry meters;

    public AcquirerClient(
            AcquirerProperties properties, AcquirerResilience resilience, MeterRegistry meters) {
        this.properties = properties;
        this.resilience = resilience;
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

    /**
     * One call, through the breaker (P11-2, P11-3); an inquiry also through the bulkhead (P11-5);
     * an operation whose connection was refused is tried again (P11-6). Every way out is an
     * outcome.
     */
    private AcquirerOutcome call(
            AcquirerOperation operation,
            String requestId,
            HttpRequest request,
            boolean inquiry,
            String callName) {
        Timer.Sample sample = Timer.start(meters);
        Result result;
        if (inquiry && !resilience.inquiries().tryAcquirePermission()) {
            // as many inquiries in flight as allowed: the saga asks again later
            result =
                    new Result(
                            new Unknown(UnknownOutcomeReason.ACQUIRER_UNREACHABLE),
                            "bulkhead_full");
        } else {
            try {
                result = attempt(operation, requestId, request, inquiry);
                for (int retry = 1;
                        !inquiry && retry <= resilience.connectRetries() && result.refused();
                        retry++) {
                    if (!pause()) {
                        break;
                    }
                    meters.counter("paystream.acquirer.connect_retries", "operation", callName)
                            .increment();
                    result = attempt(operation, requestId, request, false);
                }
            } finally {
                if (inquiry) {
                    resilience.inquiries().onComplete();
                }
            }
        }
        AcquirerOutcome outcome = result.outcome();
        sample.stop(
                meters.timer(
                        "paystream.acquirer.latency",
                        "operation",
                        callName,
                        "outcome",
                        result.tag()));
        meters.counter("paystream.acquirer.calls", "operation", callName, "outcome", result.tag())
                .increment();
        log.info("acquirer {} {} -> {} ({})", callName, requestId, outcome, result.tag());
        return outcome;
    }

    /**
     * One try through the breaker. An open breaker sends nothing: for an operation that is "never
     * sent", FAILED acquirer_unreachable; for an inquiry, UNKNOWN (P11-3).
     */
    private Result attempt(
            AcquirerOperation operation, String requestId, HttpRequest request, boolean inquiry) {
        CircuitBreaker breaker = resilience.breaker(inquiry);
        if (!breaker.tryAcquirePermission()) {
            return new Result(
                    OutcomeClassifier.fromException(SHORT_CIRCUITED, inquiry), "short_circuited");
        }
        long start = System.nanoTime();
        AcquirerOutcome outcome;
        int status = 0;
        try {
            HttpResponse<String> response =
                    http.send(request, HttpResponse.BodyHandlers.ofString());
            status = response.statusCode();
            outcome =
                    OutcomeClassifier.fromResponse(
                            operation, requestId, status, response.body(), inquiry);
        } catch (IOException e) {
            outcome = OutcomeClassifier.fromException(e, inquiry);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            // Shutting down mid-call: we can't know what the bank did.
            outcome = OutcomeClassifier.fromException(new IOException("interrupted", e), inquiry);
        } catch (RuntimeException e) {
            breaker.releasePermission(); // a bug of ours, not the bank's health
            throw e;
        }
        long took = System.nanoTime() - start;
        if (AcquirerResilience.isFailure(outcome, status)) {
            breaker.onError(took, TimeUnit.NANOSECONDS, new AcquirerTrouble(outcome));
        } else {
            breaker.onSuccess(took, TimeUnit.NANOSECONDS);
        }
        return new Result(outcome, outcome.getClass().getSimpleName().toLowerCase(Locale.ROOT));
    }

    /** 50 to 150 ms, jittered so instances don't retry in step. False if interrupted. */
    private static boolean pause() {
        try {
            Thread.sleep(ThreadLocalRandom.current().nextLong(50, 151));
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /** An outcome and the {@code outcome} tag of the metrics. */
    private record Result(AcquirerOutcome outcome, String tag) {

        /** The connection was refused by the bank itself (not by our breaker): nothing sent. */
        boolean refused() {
            return outcome instanceof Failed f
                    && f.code() == OperationFailureCode.ACQUIRER_UNREACHABLE
                    && !tag.equals("short_circuited");
        }
    }

    /** What the breaker records as the error of a failed call: no stack trace, never thrown. */
    private static final class AcquirerTrouble extends RuntimeException {
        AcquirerTrouble(AcquirerOutcome outcome) {
            super(outcome.toString(), null, false, false);
        }
    }
}
