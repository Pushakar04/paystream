package com.paystream.common.error;

import java.util.Locale;

/**
 * Stable, machine-readable error codes of the public API (blueprint §7.4).
 *
 * <p>Clients branch on {@code code}, never on the human-readable {@code detail}, so codes are part
 * of the API contract: add new ones freely, never rename or repurpose existing ones.
 *
 * <p>The HTTP status is a plain {@code int} because this module is framework-free.
 */
public enum ErrorCode {
    // 400
    VALIDATION_FAILED(400, "Request validation failed"),
    IDEMPOTENCY_KEY_MISSING(400, "Idempotency-Key header is required"),
    IDEMPOTENCY_KEY_INVALID(400, "Idempotency-Key header is malformed"),
    BAD_REQUEST(400, "Bad request"),
    // 401 / 403
    AUTHENTICATION_FAILED(401, "Authentication failed"),
    FORBIDDEN(403, "Forbidden"),
    MODE_MISMATCH(403, "Test/live mode mismatch"),
    INSUFFICIENT_ROLE(403, "Your role does not allow this action"),
    LIVE_MODE_NOT_ENABLED(403, "Live mode is not enabled for this merchant"),
    // 404 / 405 / 406 / 413 / 415
    RESOURCE_NOT_FOUND(404, "Resource not found"),
    METHOD_NOT_ALLOWED(405, "Method not allowed"),
    NOT_ACCEPTABLE(406, "Not acceptable"),
    PAYLOAD_TOO_LARGE(413, "Payload too large"),
    UNSUPPORTED_MEDIA_TYPE(415, "Unsupported media type"),
    // 409
    REQUEST_IN_PROGRESS(409, "A request with this Idempotency-Key is in progress"),
    INVALID_STATE_TRANSITION(409, "Invalid state transition"),
    CONCURRENT_MODIFICATION(409, "Concurrent modification"),
    CONFLICT(409, "Conflict"),
    CAPTURE_NOT_ALLOWED(409, "This payment is captured automatically"),
    REFUND_NOT_ALLOWED(409, "This payment can't be refunded"),
    EMAIL_ALREADY_REGISTERED(409, "Email already registered"),
    LAST_OWNER(409, "A merchant must keep at least one active owner"),
    ENDPOINT_LIMIT_REACHED(409, "Webhook endpoint limit reached"),
    DELIVERY_IN_PROGRESS(409, "This webhook delivery is still being sent"),
    ENDPOINT_DISABLED(409, "The webhook endpoint is disabled"),
    // 422
    IDEMPOTENCY_KEY_REUSED(422, "Idempotency key reused with a different request"),
    AMOUNT_EXCEEDS_CAPTURABLE(422, "Amount exceeds capturable amount"),
    REFUND_EXCEEDS_AVAILABLE(422, "Refund exceeds available amount"),
    PAYMENT_EXPIRED(422, "Payment expired"),
    API_KEY_LIMIT_REACHED(422, "Active API key limit reached"),
    URL_NOT_ALLOWED(422, "This URL can't receive webhooks"),
    UNKNOWN_EVENT_TYPE(422, "Unknown event type"),
    // 429 / 431
    RATE_LIMITED(429, "Too many requests"),
    REQUEST_HEADERS_TOO_LARGE(431, "Request headers too large"),
    // 5xx
    INTERNAL_ERROR(500, "Internal error"),
    SERVICE_UNAVAILABLE(503, "Service unavailable");

    private final int httpStatus;
    private final String title;

    ErrorCode(int httpStatus, String title) {
        this.httpStatus = httpStatus;
        this.title = title;
    }

    public int httpStatus() {
        return httpStatus;
    }

    public String title() {
        return title;
    }

    /** URL-friendly form used in the problem {@code type}, e.g. {@code idempotency-key-reused}. */
    public String slug() {
        return name().toLowerCase(Locale.ROOT).replace('_', '-');
    }

    /**
     * Best-effort mapping for errors raised by the framework itself (e.g. 405 for a wrong HTTP
     * method), where no domain code exists.
     */
    public static ErrorCode fromHttpStatus(int status) {
        return switch (status) {
            case 400 -> VALIDATION_FAILED;
            case 401 -> AUTHENTICATION_FAILED;
            case 403 -> FORBIDDEN;
            case 404 -> RESOURCE_NOT_FOUND;
            case 405 -> METHOD_NOT_ALLOWED;
            case 406 -> NOT_ACCEPTABLE;
            case 409 -> CONFLICT;
            case 413 -> PAYLOAD_TOO_LARGE;
            case 415 -> UNSUPPORTED_MEDIA_TYPE;
            case 429 -> RATE_LIMITED;
            case 431 -> REQUEST_HEADERS_TOO_LARGE;
            case 503 -> SERVICE_UNAVAILABLE;
            default -> status >= 500 ? INTERNAL_ERROR : BAD_REQUEST;
        };
    }
}
