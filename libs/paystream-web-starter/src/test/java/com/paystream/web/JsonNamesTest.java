package com.paystream.web;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class JsonNamesTest {

    @Test
    void convertsNestedCamelCasePaths() {
        assertThat(JsonNames.toSnakeCase("amount")).isEqualTo("amount");
        assertThat(JsonNames.toSnakeCase("merchantReference")).isEqualTo("merchant_reference");
        assertThat(JsonNames.toSnakeCase("paymentMethod.cardLast4"))
                .isEqualTo("payment_method.card_last4");
        assertThat(JsonNames.toSnakeCase("items[0].unitPrice")).isEqualTo("items[0].unit_price");
    }
}
