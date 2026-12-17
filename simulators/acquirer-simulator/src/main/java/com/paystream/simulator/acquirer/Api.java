package com.paystream.simulator.acquirer;

import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * The simulator's HTTP contract: the "acquirer API" that authorization-service codes against (§3).
 * JSON is snake_case. All money is in minor units.
 */
public final class Api {

    private Api() {}

    public record AuthorizeRequest(String requestId, Long amount, String currency, String token) {}

    public record CaptureRequest(
            String requestId, String authorizationRequestId, Long amount, String currency) {}

    public record VoidRequest(String requestId, String authorizationRequestId) {}

    /** Phase 9b: give back {@code amount} of the capture {@code captureRequestId}. */
    public record RefundRequest(
            String requestId, String captureRequestId, Long amount, String currency) {}

    public enum Operation {
        AUTHORIZE,
        CAPTURE,
        VOID,
        REFUND
    }

    public enum Status {
        APPROVED,
        DECLINED,
        CAPTURED,
        VOIDED,
        REFUNDED
    }

    public record Card(String brand, String last4) {}

    /**
     * The answer to every operation, and what {@code GET /status/{requestId}} returns later for the
     * same request: an inquiry sees exactly what the original call did.
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record OperationResult(
            String requestId,
            Operation operation,
            Status status,
            Long amount,
            String currency,
            String authorizationCode,
            String acquirerReference,
            Card card,
            String declineCode) {}

    /** {@code GET /status/{id}} for a request the bank never recorded. */
    public record NotFound(String requestId, String status) {
        public NotFound(String requestId) {
            this(requestId, "NOT_FOUND");
        }
    }

    public record Error(String error, String message) {}

    public record Calls(String requestId, int calls) {}
}
