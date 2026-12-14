package com.paystream.events.payment;

import com.fasterxml.jackson.annotation.JsonEnumDefaultValue;

/**
 * Payment status as published in events. Same spelling as the public API.
 *
 * <p>A copy of payment-service's domain enum, on purpose: this is the published contract, and the
 * domain enum may change faster. Open: a value this build doesn't know reads as {@link #UNKNOWN}
 * (§2.6 reader rule 2), so payment-service can add a status without breaking older consumers.
 * Producers never write {@code UNKNOWN}.
 */
public enum PaymentStatus {
    CREATED,
    AUTHORIZATION_PENDING,
    AUTHORIZED,
    DECLINED,
    OUTCOME_UNKNOWN,
    FAILED,
    CAPTURE_PENDING,
    CAPTURED,
    CAPTURE_UNKNOWN,
    PARTIALLY_REFUNDED,
    REFUNDED,
    CANCELLED,
    EXPIRED,
    @JsonEnumDefaultValue
    UNKNOWN
}
