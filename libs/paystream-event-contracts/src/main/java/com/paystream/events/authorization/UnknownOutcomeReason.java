package com.paystream.events.authorization;

import com.fasterxml.jackson.annotation.JsonEnumDefaultValue;
import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * Why the outcome of a sent request is unknown: the acquirer may or may not have acted on it
 * (§2.5). Lower case. Open enum. ({@code unknown} is the reader's default for a newer value, not a
 * reason a writer may send.)
 */
public enum UnknownOutcomeReason {
    /** Sent, no answer within the read timeout. */
    @JsonProperty("timeout")
    TIMEOUT,
    /** The connection broke after the request was sent. */
    @JsonProperty("connection_reset")
    CONNECTION_RESET,
    /** A 5xx: the acquirer may have processed the request before failing. */
    @JsonProperty("acquirer_5xx")
    ACQUIRER_5XX,
    /** A 2xx whose body could not be understood. */
    @JsonProperty("invalid_response")
    INVALID_RESPONSE,
    /**
     * Inquiry only (r2, PR 7b): the acquirer has no record of the request yet, but the request is
     * younger than {@code not-found-after}, so it may still be queued inside the bank (§2.5).
     */
    @JsonProperty("not_found_yet")
    NOT_FOUND_YET,
    /**
     * Inquiry only (r2, PR 7b): the status call itself could not connect. That says nothing about
     * the original request, so its outcome stays unknown.
     */
    @JsonProperty("acquirer_unreachable")
    ACQUIRER_UNREACHABLE,
    @JsonEnumDefaultValue
    @JsonProperty("unknown")
    UNKNOWN
}
