package com.paystream.events.merchant;

import com.fasterxml.jackson.annotation.JsonEnumDefaultValue;

/** Merchant status as published. Open enum: unknown values read as {@link #UNKNOWN}. */
public enum MerchantStatus {
    ACTIVE,
    SUSPENDED,
    @JsonEnumDefaultValue
    UNKNOWN
}
