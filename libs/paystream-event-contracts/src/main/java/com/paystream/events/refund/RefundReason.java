package com.paystream.events.refund;

import com.fasterxml.jackson.annotation.JsonEnumDefaultValue;
import com.fasterxml.jackson.annotation.JsonProperty;

/** Why the merchant refunds. Lower case on the wire, like the public API. Open enum. */
public enum RefundReason {
    @JsonProperty("requested_by_customer")
    REQUESTED_BY_CUSTOMER,
    @JsonProperty("duplicate")
    DUPLICATE,
    @JsonProperty("fraudulent")
    FRAUDULENT,
    @JsonEnumDefaultValue
    @JsonProperty("unknown")
    UNKNOWN
}
