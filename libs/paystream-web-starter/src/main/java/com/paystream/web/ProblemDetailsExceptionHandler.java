package com.paystream.web;

import com.paystream.common.error.ErrorCode;
import com.paystream.common.error.PaystreamException;
import io.micrometer.core.instrument.MeterRegistry;
import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.validation.FieldError;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.WebRequest;
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler;
import tools.jackson.databind.DatabindException;
import tools.jackson.databind.exc.UnrecognizedPropertyException;

/**
 * Turns every exception into an RFC 9457 {@code application/problem+json} response that follows
 * Paystream's error contract (blueprint §7.4):
 *
 * <pre>
 * { "type": ".../errors/validation-failed", "title": "...", "status": 400, "detail": "...",
 *   "code": "VALIDATION_FAILED", "request_id": "req_...", "trace_id": "...", "errors": [...] }
 * </pre>
 *
 * <h2>Design</h2>
 *
 * <ul>
 *   <li>Extends {@link ResponseEntityExceptionHandler}, which already converts all of Spring MVC's
 *       own exceptions (unsupported method, unreadable body, missing header, no handler...) into a
 *       {@link ProblemDetail}. We only enrich them in one place, {@link #handleExceptionInternal},
 *       so framework errors and our errors look identical to clients.
 *   <li>{@link PaystreamException} carries an {@link ErrorCode}: expected errors, logged at
 *       INFO/WARN without stack traces (they are not bugs).
 *   <li>Phase 11 (P11-7): the database is unreachable, slow or the work collided (no connection
 *       within the pool's timeout, a query timeout, a lock wait, a deadlock). That is temporary,
 *       not a bug: 503 {@code SERVICE_UNAVAILABLE} with {@code Retry-After: 1}, logged at WARN
 *       without a stack trace, counted as {@code paystream.http.unavailable{cause=db}}. Retrying is
 *       safe: the request's transaction rolled back, and a POST carries its idempotency key.
 *   <li>Anything else is a bug or an infrastructure failure: logged at ERROR with the stack trace,
 *       but the client only gets a generic message. Internal details (SQL, class names, hostnames)
 *       must never leak.
 * </ul>
 */
@RestControllerAdvice
public class ProblemDetailsExceptionHandler extends ResponseEntityExceptionHandler {

    static final String TYPE_BASE = "https://docs.paystream.dev/errors/";
    private static final Logger log = LoggerFactory.getLogger(ProblemDetailsExceptionHandler.class);

    /**
     * Exceptions, by class name, that mean "the database can't do it right now" (P11-7). Names, not
     * types: this starter does not depend on Spring JDBC, and the gateway has none. A subclass
     * counts: {@code CannotGetJdbcConnectionException} is a {@code
     * DataAccessResourceFailureException}, a deadlock or lock wait a {@code
     * TransientDataAccessException}, Hikari's pool timeout a {@code SQLTransientException}.
     */
    static final Set<String> TEMPORARY =
            Set.of(
                    "org.springframework.dao.TransientDataAccessException",
                    "org.springframework.dao.DataAccessResourceFailureException",
                    "org.springframework.dao.RecoverableDataAccessException",
                    "org.springframework.transaction.CannotCreateTransactionException",
                    "java.sql.SQLTransientException",
                    "java.sql.SQLRecoverableException");

    /** The wait a client is asked for when the database is unavailable. */
    static final String DB_RETRY_AFTER_SECONDS = "1";

    private final MeterRegistry meters;

    /**
     * @param meters null where there are no metrics (tests)
     */
    public ProblemDetailsExceptionHandler(MeterRegistry meters) {
        this.meters = meters;
    }

    public ProblemDetailsExceptionHandler() {
        this(null);
    }

    @ExceptionHandler(PaystreamException.class)
    public ResponseEntity<ProblemDetail> handlePaystream(PaystreamException ex) {
        ErrorCode code = ex.errorCode();
        if (code.httpStatus() >= 500) {
            log.error("Request failed with {}", code, ex);
        } else {
            log.info("Request rejected with {}: {}", code, ex.getMessage());
        }
        ProblemDetail problem =
                ProblemDetail.forStatusAndDetail(
                        HttpStatus.valueOf(code.httpStatus()), ex.getMessage());
        ResponseEntity.BodyBuilder response = ResponseEntity.status(code.httpStatus());
        // Whole seconds, rounded up: "Retry-After: 0" would invite an immediate retry storm.
        ex.retryAfter()
                .ifPresent(d ->
                        response.header(
                                HttpHeaders.RETRY_AFTER,
                                Long.toString(Math.max(1, (d.toMillis() + 999) / 1000))));
        return response.body(enrich(problem, code));
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<ProblemDetail> handleUnexpected(Exception ex) {
        Throwable temporary = temporaryCause(ex);
        if (temporary != null) {
            // one line, no stack trace: during an outage this happens on every request
            Throwable root = temporary;
            while (root.getCause() != null && root.getCause() != root) {
                root = root.getCause();
            }
            // the driver's reason, not Spring's message (which repeats the SQL text)
            log.warn(
                    "Database unavailable, answered 503: {} ({}: {})",
                    temporary.getClass().getSimpleName(),
                    root.getClass().getSimpleName(),
                    root.getMessage());
            if (meters != null) {
                meters.counter("paystream.http.unavailable", "cause", "db").increment();
            }
            ProblemDetail problem =
                    ProblemDetail.forStatusAndDetail(
                            HttpStatus.SERVICE_UNAVAILABLE,
                            "The service is temporarily unable to handle the request. Retry after"
                                    + " the Retry-After delay, with the same Idempotency-Key.");
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .header(HttpHeaders.RETRY_AFTER, DB_RETRY_AFTER_SECONDS)
                    .body(enrich(problem, ErrorCode.SERVICE_UNAVAILABLE));
        }
        log.error("Unhandled exception", ex);
        ProblemDetail problem =
                ProblemDetail.forStatusAndDetail(
                        HttpStatus.INTERNAL_SERVER_ERROR,
                        "An unexpected error occurred. Quote the request_id when contacting"
                                + " support.");
        return ResponseEntity.internalServerError().body(enrich(problem, ErrorCode.INTERNAL_ERROR));
    }

    /** Bean Validation failures on {@code @Valid @RequestBody}: list every invalid field. */
    @Override
    protected ResponseEntity<Object> handleMethodArgumentNotValid(
            MethodArgumentNotValidException ex,
            HttpHeaders headers,
            HttpStatusCode status,
            WebRequest request) {
        List<Map<String, String>> errors =
                ex.getBindingResult().getFieldErrors().stream().map(this::toFieldError).toList();
        ProblemDetail problem =
                ProblemDetail.forStatusAndDetail(
                        HttpStatus.BAD_REQUEST, "One or more fields are invalid.");
        problem.setProperty("errors", errors);
        return handleExceptionInternal(ex, problem, headers, status, request);
    }

    /**
     * Unparseable bodies. For a field-level problem (unknown field, wrong type) report the field,
     * in the client's snake_case, but never the value: it could be anything the client pasted,
     * including a card number.
     */
    @Override
    protected ResponseEntity<Object> handleHttpMessageNotReadable(
            HttpMessageNotReadableException ex,
            HttpHeaders headers,
            HttpStatusCode status,
            WebRequest request) {
        ProblemDetail problem;
        DatabindException bind = findCause(ex, DatabindException.class);
        String field = bind == null ? "" : fieldPath(bind);
        if (!field.isEmpty()) {
            boolean unknown = bind instanceof UnrecognizedPropertyException;
            problem =
                    ProblemDetail.forStatusAndDetail(
                            HttpStatus.BAD_REQUEST, "One or more fields are invalid.");
            problem.setProperty(
                    "errors",
                    List.of(
                            Map.of(
                                    "field",
                                    field,
                                    "message",
                                    unknown
                                            ? "is not a recognized field"
                                            : "has an invalid value")));
        } else {
            problem =
                    ProblemDetail.forStatusAndDetail(
                            HttpStatus.BAD_REQUEST,
                            "The request body is missing or not valid JSON.");
        }
        return handleExceptionInternal(ex, problem, headers, status, request);
    }

    /** Single choke point every framework-generated problem passes through. */
    @Override
    protected ResponseEntity<Object> handleExceptionInternal(
            Exception ex,
            Object body,
            HttpHeaders headers,
            HttpStatusCode statusCode,
            WebRequest request) {
        ResponseEntity<Object> response =
                super.handleExceptionInternal(ex, body, headers, statusCode, request);
        if (response != null && response.getBody() instanceof ProblemDetail problem) {
            ErrorCode code = ErrorCode.fromHttpStatus(statusCode.value());
            if (statusCode.is5xxServerError()) {
                log.error("Framework error {}", statusCode, ex);
                problem.setDetail("An unexpected error occurred.");
            } else {
                log.info("Request rejected with {}: {}", code, safeDescription(ex));
            }
            enrich(problem, code);
        }
        return response;
    }

    /**
     * What to log about a rejected request. Spring's messages for these two exceptions include the
     * rejected <i>values</i> (a password, a pasted card number...), so only field names are logged.
     */
    static String safeDescription(Exception ex) {
        if (ex instanceof MethodArgumentNotValidException invalid) {
            return "invalid fields "
                    + invalid.getBindingResult().getFieldErrors().stream()
                            .map(e -> JsonNames.toSnakeCase(e.getField()))
                            .distinct()
                            .toList();
        }
        if (ex instanceof HttpMessageNotReadableException) {
            DatabindException bind = findCause(ex, DatabindException.class);
            return bind == null
                    ? "unreadable body"
                    : "unreadable body ("
                            + bind.getClass().getSimpleName()
                            + " at '"
                            + fieldPath(bind)
                            + "')";
        }
        return ex.getMessage();
    }

    /** The first exception in the cause chain that means "temporarily unavailable", or null. */
    static Throwable temporaryCause(Throwable ex) {
        for (Throwable t = ex; t != null; t = t.getCause()) {
            for (Class<?> c = t.getClass(); c != null; c = c.getSuperclass()) {
                if (TEMPORARY.contains(c.getName())) {
                    return t;
                }
            }
            if (t.getCause() == t) {
                break;
            }
        }
        return null;
    }

    private static String fieldPath(DatabindException ex) {
        StringBuilder path = new StringBuilder();
        for (DatabindException.Reference ref : ex.getPath()) {
            if (ref.getPropertyName() != null) {
                if (!path.isEmpty()) {
                    path.append('.');
                }
                path.append(ref.getPropertyName());
            } else if (ref.getIndex() >= 0) {
                path.append('[').append(ref.getIndex()).append(']');
            }
        }
        return path.toString();
    }

    private static <T extends Throwable> T findCause(Throwable t, Class<T> type) {
        for (Throwable c = t; c != null; c = c.getCause()) {
            if (type.isInstance(c)) {
                return type.cast(c);
            }
        }
        return null;
    }

    private ProblemDetail enrich(ProblemDetail problem, ErrorCode code) {
        problem.setType(URI.create(TYPE_BASE + code.slug()));
        problem.setTitle(code.title());
        problem.setProperty("code", code.name());
        problem.setProperty("request_id", RequestIdFilter.current());
        String traceId = MDC.get("traceId"); // populated once tracing is enabled
        if (traceId != null) {
            problem.setProperty("trace_id", traceId);
        }
        return problem;
    }

    private Map<String, String> toFieldError(FieldError error) {
        return Map.of(
                "field",
                JsonNames.toSnakeCase(error.getField()),
                "message",
                error.getDefaultMessage() == null ? "is invalid" : error.getDefaultMessage());
    }
}
