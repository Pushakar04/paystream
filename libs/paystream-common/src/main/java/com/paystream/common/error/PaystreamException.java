package com.paystream.common.error;

import java.time.Duration;
import java.util.Objects;
import java.util.Optional;

/**
 * Base class for expected, client-facing errors. The web layer turns it into an RFC 9457 problem
 * response using {@link #errorCode()}.
 *
 * <p>Throw a subclass (or this class) for business-rule violations the client can act on. Do not
 * use it for programming errors or infrastructure failures: those surface as {@code INTERNAL_ERROR}
 * and are logged with a stack trace.
 *
 * <p>{@code detail} is shown to API clients, so it must never contain secrets, SQL, stack traces or
 * another merchant's data.
 */
public class PaystreamException extends RuntimeException {

    private final ErrorCode errorCode;

    public PaystreamException(ErrorCode errorCode, String detail) {
        super(detail);
        this.errorCode = Objects.requireNonNull(errorCode, "errorCode");
    }

    public PaystreamException(ErrorCode errorCode, String detail, Throwable cause) {
        super(detail, cause);
        this.errorCode = Objects.requireNonNull(errorCode, "errorCode");
    }

    public ErrorCode errorCode() {
        return errorCode;
    }

    /**
     * When the client may usefully retry, sent as the {@code Retry-After} header (e.g. {@code 409
     * REQUEST_IN_PROGRESS}). Empty by default: most errors don't go away by waiting.
     */
    public Optional<Duration> retryAfter() {
        return Optional.empty();
    }

    /** A {@link PaystreamException} the client should retry after {@code retryAfter}. */
    public static PaystreamException retryLater(
            ErrorCode errorCode, String detail, Duration retryAfter) {
        Objects.requireNonNull(retryAfter, "retryAfter");
        return new PaystreamException(errorCode, detail) {
            @Override
            public Optional<Duration> retryAfter() {
                return Optional.of(retryAfter);
            }
        };
    }
}
