package com.paystream.notification.messaging;

import com.paystream.events.DecodeResult;
import com.paystream.events.EventCodec;
import com.paystream.notification.endpoint.EventTypes;
import com.paystream.notification.event.FanOut;
import io.micrometer.core.instrument.MeterRegistry;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.springframework.kafka.listener.MessageListener;

/**
 * Reads every payment event and turns the public ones into deliveries (design §2.4).
 *
 * <p>Non-public types ({@code payment.created}, the {@code *_pending} states, {@code
 * refund.created}) are skipped <b>before</b> the inbox: no database work. A public type of a
 * <b>version this build doesn't know</b> is dead-lettered, not skipped: skipping would silently
 * drop webhooks merchants are waiting for. Deploy a build that knows it, then replay. An unknown
 * type is skipped (a new internal event is not a webhook until it is mapped). An undecodable
 * message goes to the DLT.
 */
public class PaymentEventsListener implements MessageListener<String, byte[]> {

    private final EventCodec codec;
    private final FanOut fanOut;
    private final MeterRegistry meters;

    public PaymentEventsListener(EventCodec codec, FanOut fanOut, MeterRegistry meters) {
        this.codec = codec;
        this.fanOut = fanOut;
        this.meters = meters;
    }

    @Override
    public void onMessage(ConsumerRecord<String, byte[]> record) {
        switch (codec.decode(record.value())) {
            case DecodeResult.Decoded(var envelope) -> {
                if (EventTypes.PUBLIC.contains(envelope.eventType())) {
                    fanOut.accept(envelope);
                } else {
                    skipped(envelope.eventType());
                }
            }
            case DecodeResult.Unknown u -> {
                if (EventTypes.PUBLIC.contains(u.eventType())) {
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
                    throw new RejectedEventException("malformed payment event: " + m.reason());
        }
    }

    private void skipped(String type) {
        meters.counter("paystream.webhooks.events.skipped", "type", type).increment();
    }
}
