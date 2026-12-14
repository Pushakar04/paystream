package com.paystream.events;

import com.paystream.common.id.IdPrefix;

/** The kinds of things events are about, with the public-ID prefix of each. */
public enum AggregateType {
    PAYMENT("payment", IdPrefix.PAYMENT, true),
    MERCHANT("merchant", IdPrefix.MERCHANT, false),
    API_KEY("api_key", IdPrefix.API_KEY, true);

    private final String wireName;
    private final IdPrefix idPrefix;
    private final boolean modeSpecific;

    AggregateType(String wireName, IdPrefix idPrefix, boolean modeSpecific) {
        this.wireName = wireName;
        this.idPrefix = idPrefix;
        this.modeSpecific = modeSpecific;
    }

    public String wireName() {
        return wireName;
    }

    public IdPrefix idPrefix() {
        return idPrefix;
    }

    /**
     * Payments and API keys belong to test or live mode, so their events carry {@code livemode}. A
     * merchant exists in both modes: its events carry {@code livemode: null}, because any boolean
     * would be a lie.
     */
    public boolean modeSpecific() {
        return modeSpecific;
    }

    public static AggregateType fromWireName(String value) {
        for (AggregateType t : values()) {
            if (t.wireName.equals(value)) {
                return t;
            }
        }
        throw new IllegalArgumentException("unknown aggregate_type '" + value + "'");
    }
}
