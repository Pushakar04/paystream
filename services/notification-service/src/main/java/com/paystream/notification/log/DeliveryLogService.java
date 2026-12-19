package com.paystream.notification.log;

import com.paystream.common.error.ErrorCode;
import com.paystream.common.error.PaystreamException;
import com.paystream.common.id.IdPrefix;
import com.paystream.common.id.PublicIds;
import com.paystream.notification.audit.AuditLog;
import com.paystream.notification.audit.AuditLog.Action;
import com.paystream.notification.delivery.DeliveryWake;
import com.paystream.notification.endpoint.Access;
import com.paystream.notification.endpoint.EndpointService;
import com.paystream.notification.infrastructure.DeliveryLogStore;
import com.paystream.notification.infrastructure.DeliveryLogStore.Attempt;
import com.paystream.notification.infrastructure.DeliveryLogStore.Cursor;
import com.paystream.notification.infrastructure.DeliveryLogStore.Entry;
import com.paystream.notification.infrastructure.DeliveryLogStore.StoredEvent;
import com.paystream.notification.infrastructure.DeliveryStore;
import com.paystream.security.Caller;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * The delivery log and manual redelivery (design §2.9, §5.1). Same visibility rules as endpoints
 * ({@link Access}): scoped by merchant, API keys see their mode only, anything not visible is 404.
 */
@Service
public class DeliveryLogService {

    public static final int DEFAULT_LIMIT = 20;
    public static final int MAX_LIMIT = 100;
    static final Set<String> STATUSES = Set.of("pending", "in_flight", "succeeded", "dead");

    public record Page(List<Entry> data, boolean hasMore) {}

    public record Detail(Entry delivery, List<Attempt> attempts) {}

    private final DeliveryLogStore log;
    private final DeliveryStore deliveries;
    private final EndpointService endpoints;
    private final DeliveryWake wake;
    private final MeterRegistry meters;
    private final AuditLog audit;
    private final Clock clock;

    public DeliveryLogService(
            DeliveryLogStore log,
            DeliveryStore deliveries,
            EndpointService endpoints,
            DeliveryWake wake,
            MeterRegistry meters,
            AuditLog audit,
            Clock clock) {
        this.log = log;
        this.deliveries = deliveries;
        this.endpoints = endpoints;
        this.wake = wake;
        this.meters = meters;
        this.audit = audit;
        this.clock = clock;
    }

    /** The public body exactly as it was sent (and is signed on every attempt). */
    @Transactional(readOnly = true)
    public StoredEvent event(Caller caller, UUID eventId) {
        Access.requireRead(caller);
        return log.event(caller.merchantId(), eventId)
                .filter(e -> Access.sees(caller, e.livemode()))
                .orElseThrow(() ->
                        new PaystreamException(ErrorCode.RESOURCE_NOT_FOUND, "No such event."));
    }

    @Transactional(readOnly = true)
    public List<Entry> eventDeliveries(Caller caller, UUID eventId) {
        event(caller, eventId);
        return log.forEvent(caller.merchantId(), eventId);
    }

    /**
     * @param status {@code pending}, {@code in_flight}, {@code succeeded}, {@code dead}, or null
     * @param startingAfter the last delivery of the previous page, or null
     */
    @Transactional(readOnly = true)
    public Page endpointLog(
            Caller caller, UUID endpointId, String status, UUID startingAfter, Integer limit) {
        endpoints.get(caller, endpointId); // read rights, merchant, mode: 404 otherwise
        int n = limit == null ? DEFAULT_LIMIT : limit;
        if (n < 1 || n > MAX_LIMIT) {
            throw new PaystreamException(
                    ErrorCode.VALIDATION_FAILED, "limit must be between 1 and " + MAX_LIMIT + ".");
        }
        String column = null;
        if (status != null) {
            if (!STATUSES.contains(status)) {
                throw new PaystreamException(
                        ErrorCode.VALIDATION_FAILED,
                        "status must be one of pending, in_flight, succeeded, dead.");
            }
            column = status.toUpperCase(Locale.ROOT);
        }
        Cursor after = null;
        if (startingAfter != null) {
            after =
                    log.cursor(endpointId, startingAfter)
                            .orElseThrow(() ->
                                    new PaystreamException(
                                            ErrorCode.VALIDATION_FAILED,
                                            "starting_after must be a delivery of this endpoint."));
        }
        List<Entry> rows = log.forEndpoint(caller.merchantId(), endpointId, column, after, n + 1);
        boolean more = rows.size() > n;
        return new Page(more ? rows.subList(0, n) : rows, more);
    }

    @Transactional(readOnly = true)
    public Detail delivery(Caller caller, UUID deliveryId) {
        Access.requireRead(caller);
        Entry e = visible(caller, deliveryId);
        return new Detail(e, log.attempts(deliveryId));
    }

    /**
     * Makes a finished delivery due now, as one extra attempt (§2.9). Not for a delivery that is
     * still being sent (409 {@code DELIVERY_IN_PROGRESS}) or one whose endpoint is disabled (409
     * {@code ENDPOINT_DISABLED}: enable it first).
     */
    @Transactional
    public Entry redeliver(Caller caller, UUID deliveryId) {
        Access.requireWrite(caller, "Redelivering webhooks");
        Entry e = visible(caller, deliveryId);
        if (!e.endpointStatus().equals("ENABLED")) {
            throw new PaystreamException(
                    ErrorCode.ENDPOINT_DISABLED,
                    "The endpoint is disabled; enable it, then redeliver.");
        }
        if (!deliveries.redeliver(deliveryId, clock.instant())) {
            throw new PaystreamException(
                    ErrorCode.DELIVERY_IN_PROGRESS,
                    "This delivery is still being sent; redeliver it once it has finished.");
        }
        audit.record(
                caller,
                e.livemode(),
                Action.DELIVERY_REDELIVERED,
                deliveryId,
                Map.of("endpoint_id", PublicIds.encode(IdPrefix.WEBHOOK_ENDPOINT, e.endpointId())));
        meters.counter("paystream.webhooks.redeliveries").increment();
        TransactionSynchronizationManager.registerSynchronization(
                new TransactionSynchronization() {
                    @Override
                    public void afterCommit() {
                        wake.wake();
                    }
                });
        return visible(caller, deliveryId);
    }

    private Entry visible(Caller caller, UUID deliveryId) {
        return log.find(caller.merchantId(), deliveryId)
                .filter(e -> Access.sees(caller, e.livemode()))
                .orElseThrow(() ->
                        new PaystreamException(
                                ErrorCode.RESOURCE_NOT_FOUND, "No such webhook delivery."));
    }
}
