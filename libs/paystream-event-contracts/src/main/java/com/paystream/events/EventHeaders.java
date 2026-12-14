package com.paystream.events;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Kafka record headers every event carries (§2.2). They copy {@code event_type} and {@code
 * event_version} so tools and consumers can route or skip a message without parsing it. The value
 * stays the source of truth.
 *
 * <p>Kept as plain strings so this library doesn't depend on the Kafka client; producers convert to
 * UTF-8 bytes. {@code traceparent} is added by the publisher once tracing exists.
 */
public final class EventHeaders {

    public static final String EVENT_TYPE = "event_type";
    public static final String EVENT_VERSION = "event_version";
    public static final String CONTENT_TYPE = "content-type";
    public static final String TRACEPARENT = "traceparent";
    public static final String JSON = "application/json";

    private EventHeaders() {}

    public static Map<String, String> of(EventEnvelope envelope) {
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put(EVENT_TYPE, envelope.eventType());
        headers.put(EVENT_VERSION, Integer.toString(envelope.eventVersion()));
        headers.put(CONTENT_TYPE, JSON);
        return headers;
    }
}
