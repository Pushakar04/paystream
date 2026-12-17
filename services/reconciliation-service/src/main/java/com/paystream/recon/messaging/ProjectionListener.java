package com.paystream.recon.messaging;

import com.paystream.events.DecodeResult;
import com.paystream.events.EventCodec;
import com.paystream.recon.projection.ProjectionStore;
import com.paystream.recon.projection.Projections;
import io.micrometer.core.instrument.MeterRegistry;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.springframework.kafka.listener.MessageListener;

/**
 * Feeds the projections from three topics (phase-09 §2.9). The ~20 other event types on them are
 * skipped before any database work. Same stance as the ledger's listener: an event type
 * reconciliation reads, in a version this build doesn't know, is dead-lettered (skipping it would
 * make the next run report a false discrepancy); an unknown type is skipped; an undecodable message
 * is dead-lettered. One record at a time per partition, offset committed after the upsert.
 */
public class ProjectionListener implements MessageListener<String, byte[]> {

    private final EventCodec codec;
    private final ProjectionStore store;
    private final MeterRegistry meters;

    public ProjectionListener(EventCodec codec, ProjectionStore store, MeterRegistry meters) {
        this.codec = codec;
        this.store = store;
        this.meters = meters;
    }

    @Override
    public void onMessage(ConsumerRecord<String, byte[]> record) {
        switch (codec.decode(record.value())) {
            case DecodeResult.Decoded(var envelope) -> {
                if (Projections.CONSUMED.contains(envelope.type())) {
                    store.apply(Projections.facts(envelope));
                    meters.counter(
                                    "paystream.recon.events.projected",
                                    "type",
                                    envelope.type().type())
                            .increment();
                } else {
                    skipped(envelope.type().type());
                }
            }
            case DecodeResult.Unknown u -> {
                if (Projections.CONSUMED.stream().anyMatch(t -> t.type().equals(u.eventType()))) {
                    throw new RejectedEventException(
                            u.eventType()
                                    + " v"
                                    + u.eventVersion()
                                    + " is not known to this build: deploy one that knows it,"
                                    + " then replay the DLT");
                }
                skipped("unknown");
            }
            case DecodeResult.Malformed m ->
                    throw new RejectedEventException(
                            "malformed event on " + record.topic() + ": " + m.reason());
        }
    }

    private void skipped(String type) {
        meters.counter("paystream.recon.events.skipped", "type", type).increment();
    }
}
