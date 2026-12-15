package com.paystream.events.authorization;

import com.fasterxml.jackson.annotation.JsonEnumDefaultValue;
import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * Why an operation definitely did not happen at the acquirer (§2.5). Lower case. Open enum.
 *
 * <ul>
 *   <li>{@code acquirer_unreachable}: the connection was never made, so nothing was sent;
 *   <li>{@code acquirer_rejected_request}: a 4xx, the acquirer refused the request itself;
 *   <li>{@code not_processed}: after an unknown outcome, the acquirer still had no record of the
 *       request once {@code not-found-after} had passed.
 * </ul>
 */
public enum OperationFailureCode {
    @JsonProperty("acquirer_unreachable")
    ACQUIRER_UNREACHABLE,
    @JsonProperty("acquirer_rejected_request")
    ACQUIRER_REJECTED_REQUEST,
    @JsonProperty("not_processed")
    NOT_PROCESSED,
    @JsonEnumDefaultValue
    @JsonProperty("unknown")
    UNKNOWN
}
