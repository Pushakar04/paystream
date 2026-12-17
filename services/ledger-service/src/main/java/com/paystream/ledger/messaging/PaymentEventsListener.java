package com.paystream.ledger.messaging;

import com.paystream.events.DecodeResult;
import com.paystream.events.EventCodec;
import com.paystream.events.EventType;
import com.paystream.ledger.application.PaymentBooking;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.util.Set;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.springframework.kafka.listener.MessageListener;

/**
 * Reads every payment event, books those where money moved (design §2.12): {@code payment.captured}
 * and, since Phase 9, {@code refund.succeeded} (phase-09 §2.6). They share the payment topic and
 * its key, so a refund is always booked after the capture it reduces.
 *
 * <p>The payment topic carries ~10 event types per payment; the ledger needs two. The others are
 * skipped <b>before</b> the inbox, so they cost no database write.
 *
 * <p>Skipping is only safe for events the ledger really doesn't need. A booked type of a <b>version
 * this build doesn't know</b> is money it would silently leave unbooked, so it is dead-lettered
 * instead: deploy a ledger that knows the version, then replay. An unknown type is skipped (a new
 * kind of payment event is not money moving). An undecodable message can't be told apart, so it is
 * dead-lettered too.
 *
 * <p>One record at a time per partition: a payment's events are handled in order (blocking retries,
 * §2.12). The offset is committed after this returns, i.e. after the booking committed.
 */
public class PaymentEventsListener implements MessageListener<String, byte[]> {

    private final EventCodec codec;

    /** What the ledger books; any version of these it can't read is dead-lettered. */
    static final Set<EventType> BOOKED =
            Set.of(EventType.PAYMENT_CAPTURED_V1, EventType.REFUND_SUCCEEDED_V1);

    private final PaymentBooking booking;
    private final MeterRegistry meters;

    public PaymentEventsListener(EventCodec codec, PaymentBooking booking, MeterRegistry meters) {
        this.codec = codec;
        this.booking = booking;
        this.meters = meters;
    }

    @Override
    public void onMessage(ConsumerRecord<String, byte[]> record) {
        switch (codec.decode(record.value())) {
            case DecodeResult.Decoded(var envelope) -> {
                if (BOOKED.contains(envelope.type())) {
                    Timer.Sample sample = Timer.start(meters);
                    booking.book(envelope);
                    sample.stop(meters.timer("paystream.ledger.posting"));
                } else {
                    skipped(envelope.type().type());
                }
            }
            case DecodeResult.Unknown u -> {
                if (BOOKED.stream().anyMatch(t -> t.type().equals(u.eventType()))) {
                    throw new RejectedEventException(
                            u.eventType()
                                    + " v"
                                    + u.eventVersion()
                                    + " is not known to this"
                                    + " ledger: deploy one that knows it, then replay the DLT");
                }
                skipped("unknown");
            }
            case DecodeResult.Malformed m ->
                    throw new RejectedEventException("malformed payment event: " + m.reason());
        }
    }

    private void skipped(String type) {
        meters.counter("paystream.ledger.events.skipped", "type", type).increment();
    }
}
