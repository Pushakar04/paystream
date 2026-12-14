package com.paystream.events;

/**
 * The {@code data} part of an event. Implemented by one record per event type and version ({@code
 * PaymentCreatedV1}, ...).
 *
 * <p>Deliberately not sealed: payload records live in per-topic packages, and Java only allows a
 * sealed hierarchy across packages inside a named module. Consumers switch on {@link #eventType()}
 * or use {@code instanceof} patterns.
 */
public interface EventPayload {

    /** Which event type and version this payload is. Not serialized. */
    EventType eventType();

    /**
     * The public ID of the aggregate the event is about. Not serialized (it is in the envelope).
     */
    String aggregateId();
}
