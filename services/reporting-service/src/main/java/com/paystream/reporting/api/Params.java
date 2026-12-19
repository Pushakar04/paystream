package com.paystream.reporting.api;

import com.paystream.common.error.ErrorCode;
import com.paystream.common.error.PaystreamException;

/**
 * Query parameters arrive as strings and are parsed here, so a malformed value is our own 400
 * {@code validation_failed} with the parameter's name, not a framework conversion error.
 */
final class Params {

    private Params() {}

    static Integer integer(String name, String value) {
        if (value == null) {
            return null;
        }
        try {
            return Integer.valueOf(value);
        } catch (NumberFormatException e) {
            throw new PaystreamException(ErrorCode.VALIDATION_FAILED, name + " must be a number.");
        }
    }

    static Boolean bool(String name, String value) {
        if (value == null) {
            return null;
        }
        return switch (value) {
            case "true" -> true;
            case "false" -> false;
            default ->
                    throw new PaystreamException(
                            ErrorCode.VALIDATION_FAILED, name + " must be true or false.");
        };
    }
}
