package com.paystream.authorization.application;

import com.paystream.events.authorization.AcquirerOperation;

/** What TX1 inserts, as PENDING. {@code amount}/{@code currency} are null for a void. */
public record NewAttempt(
        String acquirerRequestId,
        String paymentId,
        String merchantId,
        AcquirerOperation operation,
        Long amount,
        String currency) {}
