package com.paystream.common.id;

/**
 * Prefixes of Paystream's public (externally visible) identifiers.
 *
 * <p>A prefix makes an ID self-describing ({@code pay_...} is obviously a payment), lets the API
 * reject an ID of the wrong type early (passing a refund ID to the payments endpoint fails
 * validation instead of returning a confusing 404), and makes logs and support tickets readable.
 *
 * <p>Prefixes are part of the public API contract: never rename one.
 */
public enum IdPrefix {
    MERCHANT("mer"),
    MERCHANT_USER("usr"),
    API_KEY("key"),
    PAYMENT("pay"),
    REFUND("re"),
    EVENT("evt"),
    AUDIT_EVENT("aud"),
    WEBHOOK_ENDPOINT("whe"),
    REQUEST("req"),
    /** A ledger journal entry (Phase 8): published in {@code ledger.entry_posted}. */
    JOURNAL_ENTRY("jrn"),
    /** One webhook event sent to one endpoint (Phase 10): its attempts and its log. */
    WEBHOOK_DELIVERY("whd");

    private final String value;

    IdPrefix(String value) {
        this.value = value;
    }

    /** The prefix without the trailing underscore, e.g. {@code "pay"}. */
    public String value() {
        return value;
    }
}
