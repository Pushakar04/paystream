package com.paystream.events.payment;

import com.fasterxml.jackson.annotation.JsonEnumDefaultValue;
import com.fasterxml.jackson.annotation.JsonProperty;

/** Lower case on the wire, like the public API. Only cards exist today. Open enum. */
public enum PaymentMethodType {
    @JsonProperty("card")
    CARD,
    @JsonEnumDefaultValue
    @JsonProperty("unknown")
    UNKNOWN
}
