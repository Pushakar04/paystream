package com.paystream.reporting.messaging;

import com.paystream.common.id.IdPrefix;
import com.paystream.common.id.PublicIds;
import com.paystream.events.DecodeResult;
import com.paystream.events.EventCodec;
import com.paystream.events.EventEnvelope;
import com.paystream.events.EventType;
import com.paystream.reporting.archive.ArchivedEvent;
import com.paystream.reporting.projection.EventApplier;
import com.paystream.reporting.projection.Projector;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.springframework.kafka.listener.MessageListener;

/**
 * Feeds the archive and the read models from payment and ledger events (phase-12 §2). Same stance
 * as the ledger's and reconciliation's listeners: a consumed event type in a version this build
 * doesn't know is dead-lettered (skipping it would leave the payment wrong until a rebuild); an
 * unknown type is skipped; an undecodable message is dead-lettered. One record at a time per
 * partition, offset committed after the transaction.
 */
public class ReportingListener implements MessageListener<String, byte[]> {

    private final EventCodec codec;
    private final EventApplier applier;
    private final ProjectionMetrics metrics;

    public ReportingListener(EventCodec codec, EventApplier applier, ProjectionMetrics metrics) {
        this.codec = codec;
        this.applier = applier;
        this.metrics = metrics;
    }

    @Override
    public void onMessage(ConsumerRecord<String, byte[]> record) {
        switch (codec.decode(record.value())) {
            case DecodeResult.Decoded(var envelope) -> {
                EventType type = envelope.data().eventType();
                if (!Projector.CONSUMED.contains(type)) {
                    metrics.skipped("not_consumed");
                    return;
                }
                if (applier.apply(archived(record, envelope), envelope)) {
                    metrics.applied(type.type(), envelope.occurredAt());
                } else {
                    metrics.skipped("duplicate");
                }
            }
            case DecodeResult.Unknown u -> {
                if (Projector.CONSUMED.stream().anyMatch(t -> t.type().equals(u.eventType()))) {
                    throw new RejectedEventException(
                            u.eventType()
                                    + " v"
                                    + u.eventVersion()
                                    + " is not known to this build: deploy one that knows it,"
                                    + " then replay the DLT");
                }
                metrics.skipped("unknown_type");
            }
            case DecodeResult.Malformed m ->
                    throw new RejectedEventException(
                            "malformed event on " + record.topic() + ": " + m.reason());
        }
    }

    private ArchivedEvent archived(ConsumerRecord<String, byte[]> record, EventEnvelope e) {
        return new ArchivedEvent(
                PublicIds.decode(IdPrefix.EVENT, e.eventId()),
                record.topic(),
                record.partition(),
                record.offset(),
                e.eventType(),
                e.eventVersion(),
                Projector.paymentId(e),
                Projector.merchantId(e),
                e.occurredAt(),
                metrics.now(),
                record.value());
    }
}
