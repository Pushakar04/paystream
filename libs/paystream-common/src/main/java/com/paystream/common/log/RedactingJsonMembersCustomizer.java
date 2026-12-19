package com.paystream.common.log;

import org.springframework.boot.json.JsonWriter;
import org.springframework.boot.logging.structured.StructuredLoggingJsonMembersCustomizer;

/**
 * Applies {@link SecretRedactor} to every value of every structured (JSON) log event: the message,
 * the stack trace, MDC values and key-value pairs (phase-13 §2.4, P13-5).
 *
 * <p>Registered in {@code META-INF/spring.factories}, so every service that has paystream-common
 * gets it with no configuration. Plain-text console logs (the {@code local} profile) are not
 * masked: they exist only on a developer's laptop.
 *
 * <p>Only text ({@link CharSequence}) is redacted. Boot also runs value processors on internal
 * values (the unnamed member that writes the MDC pairs gets the log event itself), and turning
 * those into strings breaks the JSON. Text is where secrets end up: the formatted message, the
 * stack trace, MDC values and string key-values. A non-text key-value object is written with its
 * {@code toString()} unredacted: don't log objects that carry secrets as key-values.
 */
public class RedactingJsonMembersCustomizer
        implements StructuredLoggingJsonMembersCustomizer<Object> {

    @Override
    public void customize(JsonWriter.Members<Object> members) {
        members.applyingValueProcessor(
                JsonWriter.ValueProcessor.of(RedactingJsonMembersCustomizer::redact));
    }

    static Object redact(Object value) {
        return value instanceof CharSequence text ? SecretRedactor.redact(text.toString()) : value;
    }
}
