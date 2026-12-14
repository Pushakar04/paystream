package com.paystream.events;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Locale;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * Decision P5-6: no free text or personal data in events. A topic is a log that every consumer
 * copies and nobody can edit, so a deletion request could never reach it. This is a tripwire, not
 * proof: it catches the obvious field names so that adding one is a reviewed decision.
 */
class NoPersonalDataTest {

    private static final List<String> FORBIDDEN =
            List.of(
                    "email",
                    "name",
                    "phone",
                    "address",
                    "description",
                    "metadata",
                    "reference",
                    "token",
                    "secret",
                    "hash",
                    "password",
                    "pan",
                    "cvv",
                    "card_number",
                    "ip");

    @ParameterizedTest
    @EnumSource(EventType.class)
    void payloadFieldsDoNotLookLikePersonalDataOrFreeText(EventType type) {
        for (var component : type.payloadClass().getRecordComponents()) {
            String field =
                    component.getName().replaceAll("([A-Z])", "_$1").toLowerCase(Locale.ROOT);
            assertThat(List.of(field.split("_")))
                    .as(type + "." + field)
                    .doesNotContainAnyElementsOf(FORBIDDEN);
        }
    }
}
