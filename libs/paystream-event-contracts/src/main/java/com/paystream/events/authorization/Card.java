package com.paystream.events.authorization;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.paystream.events.Fields;
import com.paystream.events.payment.CardBrand;

/** What the acquirer tells us about the card: network and last 4 digits only. */
public record Card(
        @JsonProperty(required = true) CardBrand brand,
        @JsonProperty(required = true) String last4) {

    public Card {
        Fields.required(brand, "card.brand");
        Fields.last4(last4, "card.last4");
    }
}
