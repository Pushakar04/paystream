package com.paystream.events.payment;

import com.fasterxml.jackson.annotation.JsonEnumDefaultValue;
import com.fasterxml.jackson.annotation.JsonProperty;

/** Lower case on the wire, like the public API ({@code requested_by_customer}). Open enum. */
public enum CancellationReason {
    @JsonProperty("requested_by_customer")
    REQUESTED_BY_CUSTOMER,
    @JsonProperty("duplicate")
    DUPLICATE,
    @JsonProperty("fraudulent")
    FRAUDULENT,
    @JsonProperty("abandoned")
    ABANDONED,
    @JsonEnumDefaultValue
    @JsonProperty("unknown")
    UNKNOWN
}
