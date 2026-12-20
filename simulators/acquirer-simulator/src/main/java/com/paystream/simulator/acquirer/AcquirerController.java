package com.paystream.simulator.acquirer;

import com.paystream.simulator.acquirer.Api.AuthorizeRequest;
import com.paystream.simulator.acquirer.Api.CaptureRequest;
import com.paystream.simulator.acquirer.Api.VoidRequest;
import java.time.Duration;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * The acquirer API (§3): {@code POST /authorize}, {@code /capture}, {@code /void}, {@code /refund}
 * (Phase 9b), {@code GET /status/{requestId}}, plus {@code /_sim/*} for tests and E2E scripts:
 * {@code /_sim/files/close} seals a day's activity file now instead of after midnight, {@code
 * /_sim/status-outage} makes the inquiry endpoint answer 503 (Phase 9 §6.3: inquiries fail, the
 * file has to resolve the outcome), {@code /_sim/outage} makes the whole bank answer 503 and {@code
 * /_sim/stats} counts what reached it (Phase 14 F12).
 *
 * <p>The ledger decides; this class only validates, waits and answers. Every call waits a random
 * latency between {@code latency-min} and {@code latency-max}; slow tokens wait {@code slow-delay}
 * instead.
 */
@RestController
public class AcquirerController {

    private static final Pattern REQUEST_ID = Pattern.compile("^[A-Za-z0-9_:.-]{1,100}$");
    private static final Pattern CURRENCY = Pattern.compile("^[A-Z]{3}$");
    private static final Pattern TOKEN = Pattern.compile("^tok_[a-z0-9_]{1,60}$");

    private final Ledger ledger;
    private final SimulatorProperties properties;
    private final ActivityFiles files; // null: memory only
    private final AtomicBoolean statusOutage = new AtomicBoolean();
    private final AtomicBoolean outage = new AtomicBoolean();
    private final Stats stats = new Stats();

    public AcquirerController(
            Ledger ledger, SimulatorProperties properties, ObjectProvider<ActivityFiles> files) {
        this.ledger = ledger;
        this.properties = properties;
        this.files = files.getIfAvailable();
    }

    @PostMapping("/authorize")
    public ResponseEntity<?> authorize(@RequestBody AuthorizeRequest r) {
        if (down(Stats.Op.AUTHORIZE)) {
            return outageAnswer();
        }
        requestId(r.requestId(), "request_id");
        amount(r.amount());
        currency(r.currency());
        if (r.token() == null || !TOKEN.matcher(r.token()).matches()) {
            throw new BadRequest("token must be tok_ followed by [a-z0-9_]");
        }
        return answer(ledger.authorize(r));
    }

    @PostMapping("/capture")
    public ResponseEntity<?> capture(@RequestBody CaptureRequest r) {
        if (down(Stats.Op.CAPTURE)) {
            return outageAnswer();
        }
        requestId(r.requestId(), "request_id");
        requestId(r.authorizationRequestId(), "authorization_request_id");
        amount(r.amount());
        currency(r.currency());
        return answer(ledger.capture(r));
    }

    @PostMapping("/void")
    public ResponseEntity<?> voidAuthorization(@RequestBody VoidRequest r) {
        if (down(Stats.Op.VOID)) {
            return outageAnswer();
        }
        requestId(r.requestId(), "request_id");
        requestId(r.authorizationRequestId(), "authorization_request_id");
        return answer(ledger.voidAuthorization(r));
    }

    @PostMapping("/refund")
    public ResponseEntity<?> refund(@RequestBody Api.RefundRequest r) {
        if (down(Stats.Op.REFUND)) {
            return outageAnswer();
        }
        requestId(r.requestId(), "request_id");
        requestId(r.captureRequestId(), "capture_request_id");
        amount(r.amount());
        currency(r.currency());
        return answer(ledger.refund(r));
    }

    /** The inquiry. Read-only, so it is never slow and never fails on purpose. */
    @GetMapping("/status/{requestId}")
    public ResponseEntity<?> status(@PathVariable String requestId) {
        if (down(Stats.Op.STATUS)) {
            return outageAnswer();
        }
        requestId(requestId, "request_id");
        sleep(latency());
        if (statusOutage.get()) {
            return error(HttpStatus.SERVICE_UNAVAILABLE, "unavailable", "status is down");
        }
        return ledger.status(requestId)
                .<ResponseEntity<?>>map(ResponseEntity::ok)
                .orElseGet(() ->
                        ResponseEntity.status(HttpStatus.NOT_FOUND)
                                .body(new Api.NotFound(requestId)));
    }

    @GetMapping("/_sim/calls/{requestId}")
    public Api.Calls calls(@PathVariable String requestId) {
        return new Api.Calls(requestId, ledger.calls(requestId));
    }

    /** Seals the activity file of {@code date} now (default: today, UTC). */
    @PostMapping("/_sim/files/close")
    public ResponseEntity<?> closeFile(@RequestParam(required = false) String date) {
        if (files == null) {
            return error(HttpStatus.CONFLICT, "no_files", "simulator.files-dir is not set");
        }
        LocalDate day;
        try {
            day = date == null ? LocalDate.now(java.time.ZoneOffset.UTC) : LocalDate.parse(date);
        } catch (DateTimeParseException e) {
            throw new BadRequest("date must be YYYY-MM-DD");
        }
        try {
            return ResponseEntity.ok(
                    Map.of(
                            "business_date",
                            day.toString(),
                            "file",
                            files.close(day).getFileName().toString()));
        } catch (IllegalStateException e) {
            return error(HttpStatus.CONFLICT, "out_of_order", e.getMessage());
        }
    }

    @PostMapping("/_sim/status-outage")
    public Map<String, Boolean> statusOutage(@RequestParam boolean enabled) {
        statusOutage.set(enabled);
        return Map.of("status_outage", enabled);
    }

    /**
     * The whole bank down (Phase 14 F12): every operation answers 503 before it is validated or
     * recorded, so a 503 means "not processed" and retrying it is safe.
     */
    @PostMapping("/_sim/outage")
    public Map<String, Boolean> outage(@RequestBody tools.jackson.databind.JsonNode body) {
        tools.jackson.databind.JsonNode enabled = body.get("enabled");
        if (enabled == null || !enabled.isBoolean()) {
            throw new BadRequest("enabled must be true or false");
        }
        outage.set(enabled.booleanValue());
        return Map.of("outage", enabled.booleanValue());
    }

    /** What reached the bank since the last reset, per operation, rejected calls included. */
    @GetMapping("/_sim/stats")
    public Map<String, Long> stats() {
        return stats.snapshot();
    }

    @PostMapping("/_sim/reset")
    public ResponseEntity<Void> reset() {
        statusOutage.set(false);
        outage.set(false);
        stats.reset();
        ledger.reset();
        return ResponseEntity.noContent().build();
    }

    /** Counts the call; true when the bank is down and the call must be refused unprocessed. */
    private boolean down(Stats.Op op) {
        stats.received(op);
        if (!outage.get()) {
            return false;
        }
        stats.rejected();
        return true;
    }

    private ResponseEntity<?> outageAnswer() {
        sleep(latency());
        return error(HttpStatus.SERVICE_UNAVAILABLE, "unavailable", "the acquirer is down");
    }

    private ResponseEntity<?> answer(Ledger.Decision d) {
        return switch (d.reply()) {
            case NOW -> {
                sleep(latency());
                yield ResponseEntity.ok(d.result());
            }
            case SLOW -> {
                sleep(properties.slowDelay());
                yield ResponseEntity.ok(d.result());
            }
            case ERROR_AFTER_PROCESSING -> {
                sleep(latency());
                yield error(
                        HttpStatus.INTERNAL_SERVER_ERROR, "internal_error", "simulated failure");
            }
            case UNAVAILABLE -> {
                sleep(latency());
                yield error(HttpStatus.SERVICE_UNAVAILABLE, "unavailable", "try again later");
            }
            case NOT_PROCESSED -> {
                sleep(properties.slowDelay());
                yield error(HttpStatus.GATEWAY_TIMEOUT, "timeout", "the request was not processed");
            }
        };
    }

    @ExceptionHandler(BadRequest.class)
    ResponseEntity<Api.Error> badRequest(BadRequest e) {
        return error(HttpStatus.BAD_REQUEST, "invalid_request", e.getMessage());
    }

    @ExceptionHandler(Ledger.ConflictException.class)
    ResponseEntity<Api.Error> conflict(Ledger.ConflictException e) {
        return error(HttpStatus.CONFLICT, "request_id_reused", e.getMessage());
    }

    @ExceptionHandler(org.springframework.http.converter.HttpMessageNotReadableException.class)
    ResponseEntity<Api.Error> unreadable() {
        return error(HttpStatus.BAD_REQUEST, "invalid_request", "body is not valid JSON");
    }

    private static ResponseEntity<Api.Error> error(HttpStatus status, String code, String message) {
        return ResponseEntity.status(status).body(new Api.Error(code, message));
    }

    private Duration latency() {
        long min = properties.latencyMin().toMillis();
        long max = properties.latencyMax().toMillis();
        return Duration.ofMillis(
                min == max ? min : ThreadLocalRandom.current().nextLong(min, max + 1));
    }

    private static void sleep(Duration d) {
        if (d.isZero()) {
            return;
        }
        try {
            Thread.sleep(d);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static void requestId(String value, String field) {
        if (value == null || !REQUEST_ID.matcher(value).matches()) {
            throw new BadRequest(field + " must be 1-100 of [A-Za-z0-9_:.-]");
        }
    }

    private static void amount(Long value) {
        if (value == null || value < 1) {
            throw new BadRequest("amount must be a positive integer (minor units)");
        }
    }

    private static void currency(String value) {
        if (value == null || !CURRENCY.matcher(value).matches()) {
            throw new BadRequest("currency must be an ISO 4217 code");
        }
    }

    static class BadRequest extends RuntimeException {
        BadRequest(String message) {
            super(message);
        }
    }
}
