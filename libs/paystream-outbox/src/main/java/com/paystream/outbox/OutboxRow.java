package com.paystream.outbox;

/**
 * A pending outbox row as the relay reads it: everything needed to send, nothing to decode.
 *
 * @param payload the exact bytes {@code EventCodec} produced (design §2.2)
 */
public record OutboxRow(
        long id,
        String eventType,
        int eventVersion,
        String topic,
        String partitionKey,
        byte[] payload,
        int publishAttempts) {}
