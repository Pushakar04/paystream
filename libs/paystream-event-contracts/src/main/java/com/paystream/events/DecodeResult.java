package com.paystream.events;

/**
 * What {@link EventCodec#decode(byte[])} found. Never an exception: a consumer must decide what to
 * do with each case, and a {@code switch} over this sealed type makes forgetting one a compile
 * error.
 */
public sealed interface DecodeResult {

    /** A valid event of a known type and version. */
    record Decoded(EventEnvelope envelope) implements DecodeResult {}

    /**
     * Well-formed enough to read its type, but this build doesn't know that type or version (a
     * newer producer, or a v2 during a migration). Rule: skip it, count it, commit the offset
     * (§2.6). Not an error.
     */
    record Unknown(String eventType, int eventVersion) implements DecodeResult {}

    /**
     * Broken: not JSON, a required field missing, an invalid ID, ... Retrying won't fix it. From
     * Phase 6 the consumer sends it to the dead-letter topic.
     */
    record Malformed(String reason) implements DecodeResult {}
}
