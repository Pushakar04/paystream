package com.paystream.common.apikey;

import com.paystream.common.error.ErrorCode;
import com.paystream.common.error.PaystreamException;
import java.util.Locale;

/**
 * Test keys move simulated money only; live keys move real money (simulated in Paystream, but
 * treated as real). The mode is part of the key text, so a test key can never be mistaken for a
 * live one.
 */
public enum ApiKeyMode {
    TEST,
    LIVE;

    /** {@code "test"} or {@code "live"}: the spelling used in keys and in the API. */
    public String lower() {
        return name().toLowerCase(Locale.ROOT);
    }

    public static ApiKeyMode fromLower(String value) {
        return switch (value) {
            case "test" -> TEST;
            case "live" -> LIVE;
            default ->
                    throw new PaystreamException(
                            ErrorCode.VALIDATION_FAILED, "mode must be 'test' or 'live'");
        };
    }
}
