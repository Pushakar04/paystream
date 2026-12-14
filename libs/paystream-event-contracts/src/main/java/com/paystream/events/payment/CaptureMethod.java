package com.paystream.events.payment;

import com.fasterxml.jackson.annotation.JsonEnumDefaultValue;

/** Same values and spelling as the public API. Open enum (see {@link PaymentStatus}). */
public enum CaptureMethod {
    AUTOMATIC,
    MANUAL,
    @JsonEnumDefaultValue
    UNKNOWN
}
