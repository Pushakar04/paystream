package com.paystream.events.authorization;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.paystream.events.Fields;
import com.paystream.events.payment.PaymentMethodType;

/**
 * What to charge: a <b>simulated token</b>, never a card number or CVV (project rule).
 *
 * <p>It travels on the commands topic (3-day retention) because authorization-service has no access
 * to payment_db. A real token is only usable with the merchant's acquirer credentials, but it is
 * still sensitive: only payment-service and authorization-service may read this topic (ACLs, Phase
 * 13), and no payment <i>event</i> carries it.
 */
public record PaymentMethod(
        @JsonProperty(required = true) PaymentMethodType type,
        @JsonProperty(required = true) String token) {

    public PaymentMethod {
        Fields.required(type, "payment_method.type");
        Fields.paymentToken(token, "payment_method.token");
    }

    /** Never print the token, not even in logs or test failures. */
    @Override
    public String toString() {
        return "PaymentMethod[type=" + type + ", token=tok_***]";
    }
}
