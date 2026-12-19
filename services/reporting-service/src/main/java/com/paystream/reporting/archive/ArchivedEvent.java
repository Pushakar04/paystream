package com.paystream.reporting.archive;

import java.time.Instant;
import java.util.UUID;

/** One row of {@code event_log}: an event exactly as received, and where it came from. */
public record ArchivedEvent(
        UUID eventId,
        String topic,
        int partition,
        long offset,
        String eventType,
        int eventVersion,
        UUID aggregateId,
        UUID merchantId,
        Instant occurredAt,
        Instant receivedAt,
        byte[] payload) {}
