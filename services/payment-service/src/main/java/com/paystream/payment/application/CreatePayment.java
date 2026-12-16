package com.paystream.payment.application;

import java.util.Map;

/**
 * A create request after HTTP-level validation; business rules are checked by PaymentService.
 *
 * @param confirm create and confirm in one call (Phase 7): the answer is AUTHORIZATION_PENDING
 */
public record CreatePayment(
        long amount,
        String currency,
        String captureMethod,
        String paymentMethodType,
        String paymentMethodToken,
        String merchantReference,
        String description,
        String customerReference,
        Map<String, String> metadata,
        boolean confirm) {}
