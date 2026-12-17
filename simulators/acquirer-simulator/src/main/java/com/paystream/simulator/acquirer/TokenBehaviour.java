package com.paystream.simulator.acquirer;

/**
 * What the simulated bank does for each test token (design §11, "Simulator tokens"). The token
 * decides the behaviour so a test or an E2E script can pick a scenario just by choosing a token,
 * with no extra control API.
 */
public enum TokenBehaviour {
    /** Approve; capture and void succeed. */
    APPROVE,
    /** Decline the authorization with the code in {@link #declineCode}. */
    DECLINE_INSUFFICIENT_FUNDS,
    DECLINE_DO_NOT_HONOR,
    /** Approve and record it, but answer only after {@code slow-delay}: "processed, timed out". */
    TIMEOUT_THEN_SUCCESS,
    /** Wait {@code slow-delay}, record nothing, answer 504: "never processed". */
    TIMEOUT_NOT_PROCESSED,
    /** Approve and record it, then answer 500. */
    ERROR_AFTER_PROCESSING,
    /** Approve; a capture is declined with {@code authorization_expired}. */
    CAPTURE_DECLINED,
    /** Approve; a capture succeeds but is answered after {@code slow-delay}. */
    CAPTURE_TIMEOUT,
    /** Approve; the first void answers 503 without doing anything, later voids succeed. */
    VOID_UNAVAILABLE_ONCE,
    /** Approve and capture; a refund is declined with {@code refund_not_allowed} (Phase 9b). */
    REFUND_DECLINED,
    /** Approve and capture; a refund succeeds but is answered after {@code slow-delay}. */
    REFUND_TIMEOUT,
    /** A token this bank doesn't know: decline with {@code invalid_token}. */
    UNKNOWN_TOKEN;

    public static TokenBehaviour of(String token) {
        return switch (token) {
            case "tok_visa", "tok_mastercard", "tok_success" -> APPROVE;
            case "tok_decline_insufficient_funds" -> DECLINE_INSUFFICIENT_FUNDS;
            case "tok_decline_do_not_honor" -> DECLINE_DO_NOT_HONOR;
            case "tok_timeout_then_success" -> TIMEOUT_THEN_SUCCESS;
            case "tok_timeout_not_processed" -> TIMEOUT_NOT_PROCESSED;
            case "tok_error_after_processing" -> ERROR_AFTER_PROCESSING;
            case "tok_capture_declined" -> CAPTURE_DECLINED;
            case "tok_capture_timeout" -> CAPTURE_TIMEOUT;
            case "tok_void_unavailable_once" -> VOID_UNAVAILABLE_ONCE;
            case "tok_refund_declined" -> REFUND_DECLINED;
            case "tok_refund_timeout" -> REFUND_TIMEOUT;
            default -> UNKNOWN_TOKEN;
        };
    }

    /** {@code null} when the token approves. */
    public String declineCode() {
        return switch (this) {
            case DECLINE_INSUFFICIENT_FUNDS -> "insufficient_funds";
            case DECLINE_DO_NOT_HONOR -> "do_not_honor";
            case UNKNOWN_TOKEN -> "invalid_token";
            default -> null;
        };
    }

    /** Card network and last 4 digits, as a real acquirer would report them. */
    public static String brand(String token) {
        return token.equals("tok_mastercard") ? "mastercard" : "visa";
    }

    public static String last4(String token) {
        return token.equals("tok_mastercard") ? "4444" : "4242";
    }
}
