package com.paystream.events.payment;

import com.fasterxml.jackson.annotation.JsonEnumDefaultValue;
import com.fasterxml.jackson.annotation.JsonProperty;

/** Card network, lower case on the wire. Open enum: new networks become {@code unknown}. */
public enum CardBrand {
    @JsonProperty("visa")
    VISA,
    @JsonProperty("mastercard")
    MASTERCARD,
    @JsonEnumDefaultValue
    @JsonProperty("unknown")
    UNKNOWN
}
