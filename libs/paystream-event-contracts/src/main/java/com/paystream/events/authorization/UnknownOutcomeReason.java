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
    @JsonEnumDefaultValue
    @JsonProperty("unknown")
    UNKNOWN
}
