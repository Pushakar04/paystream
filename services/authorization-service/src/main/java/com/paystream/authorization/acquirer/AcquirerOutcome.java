package com.paystream.authorization.acquirer;

import com.paystream.events.authorization.OperationFailureCode;
import com.paystream.events.authorization.UnknownOutcomeReason;
import com.paystream.events.payment.CardBrand;

/**
 * Every result of a call to the acquirer, classified (design §2.5, P7-5). There is no "error" case:
 * whatever happens on the wire becomes one of these, and becomes a reply.
 */
public sealed interface AcquirerOutcome {

    /** The authorization was approved: funds are on hold. */
    record Approved(
            long amount,
            String currency,
            String authorizationCode,
            String acquirerReference,
            CardBrand brand,
            String last4)
            implements AcquirerOutcome {}

    record Captured(long amount, String currency, String acquirerReference)
            implements AcquirerOutcome {}

    record Voided() implements AcquirerOutcome {}

    /** Phase 9b: the acquirer gave {@code amount} back to the payer. */
    record Refunded(long amount, String currency, String acquirerReference)
            implements AcquirerOutcome {}

    /** The acquirer processed the request and said no. */
    record Declined(String code) implements AcquirerOutcome {}

    /** The operation definitely did not happen. */
    record Failed(OperationFailureCode code) implements AcquirerOutcome {}

    /** The acquirer may or may not have acted. Never re-POSTed; resolved by inquiry. */
    record Unknown(UnknownOutcomeReason reason) implements AcquirerOutcome {}

    /** Inquiry only: the acquirer has no record of the request (yet). See §2.5's age rule. */
    record NotFound() implements AcquirerOutcome {}
}
