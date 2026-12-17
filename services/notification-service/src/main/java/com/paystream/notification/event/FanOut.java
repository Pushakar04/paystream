package com.paystream.notification.event;

import com.paystream.common.id.IdPrefix;
import com.paystream.common.id.PublicIds;
import com.paystream.common.id.UuidV7;
import com.paystream.events.EventEnvelope;
import com.paystream.inbox.Inbox;
import com.paystream.notification.delivery.DeliveryWake;
import com.paystream.notification.endpoint.EventTypes;
import com.paystream.notification.event.PublicEvents.PublicEvent;
import com.paystream.notification.infrastructure.DeliveryStore;
import com.paystream.notification.infrastructure.DeliveryStore.Subscriber;
import com.paystream.notification.messaging.NotificationTopics;
import com.paystream.notification.messaging.RejectedEventException;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * One public event → its body, rendered once, and one PENDING delivery per subscribed endpoint
 * (design §2.4). One transaction with the inbox record, so a redelivered Kafka event creates
 * nothing new and a crash leaves either everything or nothing.
 *
 * <p>Endpoints are matched when the event arrives: an endpoint created later doesn't receive older
 * events. Test events go only to test endpoints. An event no endpoint subscribes to is not stored:
 * there is nothing to send or to show in a delivery log.
 */
@Service
public class FanOut {

    private final Inbox inbox;
    private final DeliveryStore store;
    private final DeliveryWake wake;
    private final MeterRegistry meters;
    private final Clock clock;

    public FanOut(
            Inbox inbox,
            DeliveryStore store,
            DeliveryWake wake,
            MeterRegistry meters,
            Clock clock) {
        this.inbox = inbox;
        this.store = store;
        this.wake = wake;
        this.meters = meters;
        this.clock = clock;
    }

    /**
     * @return the number of deliveries created (0 for a duplicate or no subscriber)
     */
    @Transactional
    public int accept(EventEnvelope envelope) {
        PublicEvent event =
                PublicEvents.from(envelope)
                        .orElseThrow(() ->
                                new RejectedEventException(
                                        envelope.eventType() + " is not a public type"));
        if (!inbox.firstTime(NotificationTopics.GROUP, envelope.eventId())) {
            return 0;
        }
        UUID merchant = PublicIds.decode(IdPrefix.MERCHANT, envelope.merchantId());
        boolean livemode = Boolean.TRUE.equals(envelope.livemode());
        List<UUID> endpoints =
                store.enabledEndpoints(merchant, livemode).stream()
                        .filter(s -> EventTypes.matches(s.enabledEvents(), event.type()))
                        .map(Subscriber::endpointId)
                        .toList();
        meters.counter("paystream.webhooks.events", "type", event.type()).increment();
        if (endpoints.isEmpty()) {
            return 0;
        }
        Instant now = clock.instant();
        UUID eventId = PublicIds.decode(IdPrefix.EVENT, envelope.eventId());
        store.insertEvent(
                eventId,
                merchant,
                livemode,
                event.type(),
                event.objectId(),
                event.body(),
                event.created(),
                now);
        List<UUID> deliveries = endpoints.stream().map(e -> UuidV7.next()).toList();
        store.insertDeliveries(eventId, deliveries, endpoints, now);
        meters.counter("paystream.webhooks.deliveries.created").increment(endpoints.size());
        TransactionSynchronizationManager.registerSynchronization(
                new TransactionSynchronization() {
                    @Override
                    public void afterCommit() {
                        wake.wake(); // due now: don't wait for the next poll
                    }
                });
        return endpoints.size();
    }
}
