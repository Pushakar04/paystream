package com.paystream.events.authorization;

import com.fasterxml.jackson.annotation.JsonEnumDefaultValue;
import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * A money operation at the acquirer. It is also the middle part of an {@code acquirer_request_id}
 * ({@code pay_...:authorize:1}). Lower case on the wire. Open enum: {@code refund} arrived in Phase
 * 9b (revisions of the generic replies and of {@code inquire_status} list it).
 */
public enum AcquirerOperation {
    @JsonProperty("authorize")
    AUTHORIZE("authorize"),
    @JsonProperty("capture")
    CAPTURE("capture"),
    @JsonProperty("void")
    VOID("void"),
    /** Phase 9b: give back (part of) a capture. {@code n} is the refund's number in its payment. */
    @JsonProperty("refund")
    REFUND("refund"),
    @JsonEnumDefaultValue
    @JsonProperty("unknown")
    UNKNOWN("unknown");

    private final String wireName;

    AcquirerOperation(String wireName) {
        this.wireName = wireName;
    }

    public String wireName() {
        return wireName;
    }
}
