package com.paystream.recon.run;

import com.paystream.common.id.IdPrefix;
import com.paystream.common.id.PublicIds;
import com.paystream.events.EventEnvelope;
import com.paystream.events.reconciliation.DiscrepancyDetectedV1;
import com.paystream.recon.matching.Finding;
import java.time.Instant;

/** Builds {@code reconciliation.discrepancy_detected} (phase-09 §5.2). */
public final class DiscrepancyEvents {

    public static final String PRODUCER = "reconciliation-service";

    /**
     * {@code aggregate_version} 0: reconciliation doesn't change the payment and doesn't know its
     * version (as built §14.2). The run's correlation id ties the events of one run together.
     */
    public static EventEnvelope detected(
            Finding f, RunStore.Owner owner, String correlationId, Instant now) {
        DiscrepancyDetectedV1 data =
                new DiscrepancyDetectedV1(
                        f.kind(),
                        PublicIds.encode(IdPrefix.PAYMENT, f.paymentId()),
                        f.requestId(),
                        f.refundId() == null
                                ? null
                                : PublicIds.encode(IdPrefix.REFUND, f.refundId()),
                        f.businessDate().toString(),
                        positiveOrNull(f.bankAmount()),
                        positiveOrNull(f.ourAmount()),
                        now);
        return EventEnvelope.builder(data)
                .aggregateVersion(0)
                .merchantId(PublicIds.encode(IdPrefix.MERCHANT, owner.merchantId()))
                .livemode(owner.livemode())
                .occurredAt(now)
                .producer(PRODUCER)
                .correlationId(correlationId)
                .build();
    }

    private static Long positiveOrNull(Long amount) {
        return amount == null || amount <= 0 ? null : amount;
    }

    private DiscrepancyEvents() {}
}
