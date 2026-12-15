package com.paystream.events.authorization;

import com.fasterxml.jackson.annotation.JsonEnumDefaultValue;

/**
 * How authorization-service learned an outcome: the answer to its own request, or a later status
 * inquiry after an unknown outcome (§2.5). Open enum.
 */
public enum Via {
    REQUEST,
    INQUIRY,
    @JsonEnumDefaultValue
    UNKNOWN
}
