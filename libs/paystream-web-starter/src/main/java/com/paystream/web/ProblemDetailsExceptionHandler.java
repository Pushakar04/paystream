package com.paystream.web;

import com.paystream.common.error.ErrorCode;
import com.paystream.common.error.PaystreamException;
import java.net.URI;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.validation.FieldError;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.WebRequest;
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler;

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
 *   <li>Anything else is a bug or an infrastructure failure: logged at ERROR with the stack trace,
 *       but the client only gets a generic message. Internal details (SQL, class names, hostnames)
 *       must never leak.
 * </ul>
 */
@RestControllerAdvice
public class ProblemDetailsExceptionHandler extends ResponseEntityExceptionHandler {

    static final String TYPE_BASE = "https://docs.paystream.dev/errors/";
    private static final Logger log = LoggerFactory.getLogger(ProblemDetailsExceptionHandler.class);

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
        return ResponseEntity.status(code.httpStatus()).body(enrich(problem, code));
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<ProblemDetail> handleUnexpected(Exception ex) {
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
                log.info("Request rejected with {}: {}", code, ex.getMessage());
            }
            enrich(problem, code);
        }
        return response;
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
