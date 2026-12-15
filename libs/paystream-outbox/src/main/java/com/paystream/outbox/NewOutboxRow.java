package com.paystream.outbox;

import java.util.UUID;

/** What {@link OutboxWriter} inserts. Package-private plumbing between writer and repository. */
record NewOutboxRow(
        UUID eventId,
        String eventType,
        int eventVersion,
        String aggregateType,
        UUID aggregateId,
        long aggregateVersion,
        String topic,
        String partitionKey,
        byte[] payload) {}
