package com.paystream.events.authorization;

import com.fasterxml.jackson.annotation.JsonEnumDefaultValue;
import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * A money operation at the acquirer. It is also the middle part of an {@code acquirer_request_id}
 * ({@code pay_...:authorize:1}). Lower case on the wire. Open enum (refunds come in Phase 9).
 */
public enum AcquirerOperation {
    @JsonProperty("authorize")
    AUTHORIZE("authorize"),
    @JsonProperty("capture")
    CAPTURE("capture"),
    @JsonProperty("void")
    VOID("void"),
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
