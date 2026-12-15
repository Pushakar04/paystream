package com.paystream.events;

import com.paystream.common.id.IdPrefix;
import com.paystream.common.id.InvalidPublicIdException;
import com.paystream.common.id.PublicIds;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.regex.Pattern;

/**
 * Field checks shared by the envelope and every payload record.
 *
 * <p>Records call these from their compact constructors, so an invalid value can't exist in memory:
 * a producer bug fails at construction, and a malformed message fails while decoding (the codec
 * turns that into {@link DecodeResult.Malformed}). The JSON Schemas say the same thing for non-Java
 * readers; the tests keep the two in agreement.
 */
public final class Fields {

    /**
     * Largest integer every JSON reader can hold exactly. JavaScript numbers are doubles, so a
     * Node.js consumer would silently round anything above 2^53 - 1. Money must never be rounded.
     */
    public static final long MAX_SAFE_INTEGER = 9_007_199_254_740_991L;

    private static final Pattern CURRENCY = Pattern.compile("^[A-Z]{3}$");
    private static final Pattern KEY_PREFIX = Pattern.compile("^[0-9A-HJKMNP-TV-Z]{12}$");
    private static final Pattern CORRELATION_ID = Pattern.compile("^[A-Za-z0-9_-]{1,64}$");
    private static final Pattern PRODUCER = Pattern.compile("^[a-z][a-z0-9-]{1,63}$");
    private static final Pattern CODE = Pattern.compile("^[a-z][a-z0-9_]{0,63}$");
    private static final Pattern PAYMENT_TOKEN =
            Pattern.compile("^tok_(?!.*[0-9]{13})[a-z0-9_]{1,60}$");
    private static final Pattern LAST4 = Pattern.compile("^[0-9]{4}$");
    private static final Pattern AUTHORIZATION_CODE = Pattern.compile("^[A-Z0-9]{6}$");
    private static final Pattern ACQUIRER_REFERENCE = Pattern.compile("^[A-Za-z0-9_-]{1,64}$");

    private Fields() {}

    public static <T> T required(T value, String field) {
        if (value == null) {
            throw new IllegalArgumentException(field + " is required");
        }
        return value;
    }

    /** A public ID of the given type, in canonical (upper-case) form. */
    public static String publicId(IdPrefix prefix, String value, String field) {
        required(value, field);
        try {
            if (!PublicIds.encode(prefix, PublicIds.decode(prefix, value)).equals(value)) {
                throw new IllegalArgumentException(field + " must be upper case");
            }
        } catch (InvalidPublicIdException e) {
            throw new IllegalArgumentException(field + ": " + e.getMessage());
        }
        return value;
    }

    public static String nullablePublicId(IdPrefix prefix, String value, String field) {
        return value == null ? null : publicId(prefix, value, field);
    }

    /**
     * Timestamps travel with exactly millisecond precision. Truncating here (instead of rejecting)
     * lets producers pass a database timestamp straight in, and makes encode → decode return an
     * equal record.
     */
    public static Instant millis(Instant value, String field) {
        return required(value, field).truncatedTo(ChronoUnit.MILLIS);
    }

    public static long positiveAmount(long value, String field) {
        if (value < 1 || value > MAX_SAFE_INTEGER) {
            throw new IllegalArgumentException(
                    field + " must be between 1 and " + MAX_SAFE_INTEGER + " (minor units)");
        }
        return value;
    }

    public static String currency(String value, String field) {
        return matches(CURRENCY, value, field, "an upper-case ISO 4217 code");
    }

    public static String keyPrefix(String value, String field) {
        return matches(KEY_PREFIX, value, field, "12 Crockford Base32 characters");
    }

    /**
     * A machine-readable code such as {@code insufficient_funds}: lower-case snake case, never free
     * text (free text could carry personal data, and nobody can branch on it).
     */
    public static String code(String value, String field) {
        return matches(CODE, value, field, "a lower-case code of [a-z0-9_], at most 64");
    }

    /**
     * A simulated payment token. Never a card number: more than 12 digits in a row is refused, the
     * same rule as the public API (Phase 3).
     */
    public static String paymentToken(String value, String field) {
        return matches(PAYMENT_TOKEN, value, field, "tok_ followed by 1-60 of [a-z0-9_]");
    }

    public static String last4(String value, String field) {
        return matches(LAST4, value, field, "4 digits");
    }

    public static String authorizationCode(String value, String field) {
        return matches(AUTHORIZATION_CODE, value, field, "6 of [A-Z0-9]");
    }

    public static String acquirerReference(String value, String field) {
        return matches(ACQUIRER_REFERENCE, value, field, "1-64 of [A-Za-z0-9_-]");
    }

    public static String correlationId(String value, String field) {
        return value == null
                ? null
                : matches(CORRELATION_ID, value, field, "1-64 of [A-Za-z0-9_-]");
    }

    public static String producer(String value, String field) {
        return matches(PRODUCER, value, field, "a lower-case service name");
    }

    private static String matches(Pattern pattern, String value, String field, String expected) {
        required(value, field);
        if (!pattern.matcher(value).matches()) {
            throw new IllegalArgumentException(field + " must be " + expected);
        }
        return value;
    }
}
