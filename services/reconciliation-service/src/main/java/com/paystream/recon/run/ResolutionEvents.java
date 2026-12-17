package com.paystream.recon.run;

import com.paystream.common.id.IdPrefix;
import com.paystream.common.id.PublicIds;
import com.paystream.events.EventEnvelope;
import com.paystream.events.authorization.AcquirerOperation;
import com.paystream.events.authorization.Card;
import com.paystream.events.payment.CardBrand;
import com.paystream.events.reconciliation.OutcomeResolvedV1;
import com.paystream.events.reconciliation.ResolvedOutcome;
import com.paystream.recon.matching.Snapshot.Outcome;
import java.time.Instant;
import java.util.Locale;

/** Builds {@code reconciliation.outcome_resolved} (phase-09 §2.11). */
public final class ResolutionEvents {

    /**
     * Only a success carries the operation's details (a decline its reason): payment-service builds
     * from them the reply it never got.
     *
     * @throws IllegalArgumentException when the file lacks what the outcome needs (e.g. an approval
     *     without its code): the caller leaves it unannounced
     */
    public static EventEnvelope resolved(
            RunStore.PendingResolution r, String correlationId, Instant now) {
        boolean succeeded = r.outcome() == Outcome.SUCCEEDED;
        boolean declined = r.outcome() == Outcome.DECLINED;
        AcquirerOperation operation = operation(r.operation());
        boolean moves = operation != AcquirerOperation.VOID;
        OutcomeResolvedV1 data =
                new OutcomeResolvedV1(
                        PublicIds.encode(IdPrefix.PAYMENT, r.paymentId()),
                        operation,
                        r.requestId(),
                        ResolvedOutcome.valueOf(r.outcome().name()),
                        r.businessDate().toString(),
                        succeeded && moves ? r.amount() : null,
                        succeeded && moves ? r.currency() : null,
                        succeeded ? r.acquirerReference() : null,
                        succeeded && operation == AcquirerOperation.AUTHORIZE
                                ? r.authorizationCode()
                                : null,
                        succeeded
                                        && operation == AcquirerOperation.AUTHORIZE
                                        && r.cardBrand() != null
                                ? new Card(brand(r.cardBrand()), r.cardLast4())
                                : null,
                        declined ? r.declineCode() : null,
                        now);
        return EventEnvelope.builder(data)
                .aggregateVersion(0)
                .merchantId(PublicIds.encode(IdPrefix.MERCHANT, r.owner().merchantId()))
                .livemode(r.owner().livemode())
                .occurredAt(now)
                .producer(DiscrepancyEvents.PRODUCER)
                .correlationId(correlationId)
                .build();
    }

    private static AcquirerOperation operation(String word) {
        for (AcquirerOperation op : AcquirerOperation.values()) {
            if (op.wireName().equals(word)) {
                return op;
            }
        }
        return AcquirerOperation.UNKNOWN;
    }

    private static CardBrand brand(String fileBrand) {
        return switch (fileBrand.toLowerCase(Locale.ROOT)) {
            case "visa" -> CardBrand.VISA;
            case "mastercard" -> CardBrand.MASTERCARD;
            default -> CardBrand.UNKNOWN;
        };
    }

    private ResolutionEvents() {}
}
