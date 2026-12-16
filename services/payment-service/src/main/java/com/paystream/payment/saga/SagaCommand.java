package com.paystream.payment.saga;

import com.paystream.events.authorization.AcquirerOperation;

/**
 * A command the saga decided to send. {@code eventId} is chosen when deciding, because the saga
 * stores it as the id a reply must answer (P7-2). The envelope is built by {@code Commands}.
 */
public sealed interface SagaCommand {

    String eventId();

    String acquirerRequestId();

    record Authorize(String eventId, String acquirerRequestId) implements SagaCommand {}

    record Capture(
            String eventId, String acquirerRequestId, String authorizationRequestId, long amount)
            implements SagaCommand {}

    record Void(String eventId, String acquirerRequestId, String authorizationRequestId)
            implements SagaCommand {}

    record Inquire(String eventId, AcquirerOperation operation, String acquirerRequestId)
            implements SagaCommand {}
}
