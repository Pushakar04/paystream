package com.paystream.notification.messaging;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import com.paystream.events.ContractFiles;
import com.paystream.events.EventCodec;
import com.paystream.events.EventEnvelope;
import com.paystream.notification.event.FanOut;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.nio.charset.StandardCharsets;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.junit.jupiter.api.Test;

/** Which payment events become webhooks, and which go to the DLT instead of being dropped. */
class PaymentEventsListenerTest {

    final FanOut fanOut = mock(FanOut.class);
    final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    final PaymentEventsListener listener =
            new PaymentEventsListener(new EventCodec(), fanOut, meters);

    @Test
    void publicTypesFanOut() {
        listener.onMessage(record(sample("payment.captured")));
        verify(fanOut).accept(any(EventEnvelope.class));
    }

    @Test
    void internalTypesAreSkippedBeforeAnyDatabaseWork() {
        listener.onMessage(record(sample("payment.created")));
        listener.onMessage(record(sample("refund.created")));
        verify(fanOut, never()).accept(any());
        assertThat(
                        meters.counter(
                                        "paystream.webhooks.events.skipped",
                                        "type",
                                        "payment.created")
                                .count())
                .isEqualTo(1);
    }

    @Test
    void anUnknownVersionOfAPublicTypeIsDeadLetteredNotDropped() {
        String v99 =
                new String(sample("payment.captured"), StandardCharsets.UTF_8)
                        .replace("\"event_version\": 1", "\"event_version\": 99");
        assertThatThrownBy(() -> listener.onMessage(record(v99.getBytes(StandardCharsets.UTF_8))))
                .isInstanceOf(RejectedEventException.class)
                .hasMessageContaining("payment.captured v99");
        verify(fanOut, never()).accept(any());
    }

    @Test
    void anUnknownTypeIsSkipped() {
        String other =
                new String(sample("payment.created"), StandardCharsets.UTF_8)
                        .replace(
                                "\"event_type\": \"payment.created\"",
                                "\"event_type\": \"payment.teleported\"");
        listener.onMessage(record(other.getBytes(StandardCharsets.UTF_8)));
        verify(fanOut, never()).accept(any());
        assertThat(meters.counter("paystream.webhooks.events.skipped", "type", "unknown").count())
                .isEqualTo(1);
    }

    @Test
    void malformedIsDeadLettered() {
        assertThatThrownBy(() ->
                        listener.onMessage(record("not json".getBytes(StandardCharsets.UTF_8))))
                .isInstanceOf(RejectedEventException.class);
    }

    static byte[] sample(String type) {
        return ContractFiles.samples().stream()
                .filter(s -> s.eventType().equals(type))
                .findFirst()
                .orElseThrow()
                .bytes();
    }

    static ConsumerRecord<String, byte[]> record(byte[] value) {
        return new ConsumerRecord<>(NotificationTopics.SOURCE.name(), 0, 0L, "pay_x", value);
    }
}
