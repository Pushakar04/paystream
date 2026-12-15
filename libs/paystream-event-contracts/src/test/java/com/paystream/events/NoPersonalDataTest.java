package com.paystream.events;

import static org.assertj.core.api.Assertions.assertThat;

import com.paystream.events.authorization.PaymentMethod;
import com.paystream.events.payment.PaymentMethodType;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.junit.jupiter.api.Test;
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

    /**
     * Exceptions, each with its reason. Keep this list short: every entry is a field a reviewer
     * looked at and decided is not personal data or free text.
     */
    private static final Map<String, String> ALLOWED =
            Map.of(
                    "acquirer_reference",
                    "the acquirer's id for an operation (pattern-checked, never free text);"
                            + " needed for reconciliation in Phase 9",
                    "payment_method.token",
                    "a simulated token, never a card number (13+ digits refused); commands topic"
                            + " only, never in a payment event");

    @ParameterizedTest
    @EnumSource(EventType.class)
    void payloadFieldsDoNotLookLikePersonalDataOrFreeText(EventType type) {
        check(type, type.payloadClass(), "");
    }

    @Test
    void theTokenIsOnlyOnTheCommandsTopic() {
        for (EventType type : EventType.values()) {
            boolean hasToken =
                    java.util.Arrays.stream(type.payloadClass().getRecordComponents())
                            .anyMatch(c -> c.getType() == PaymentMethod.class);
            if (hasToken) {
                assertThat(type.topic())
                        .as(type.toString())
                        .isEqualTo(Topics.AUTHORIZATION_COMMANDS);
            }
        }
    }

    @Test
    void theTokenIsNeverPrinted() {
        assertThat(new PaymentMethod(PaymentMethodType.CARD, "tok_visa").toString())
                .doesNotContain("tok_visa");
    }

    /** Nested records ({@code payment_method}, {@code card}) are checked field by field too. */
    private static void check(EventType type, Class<?> record, String path) {
        for (var component : record.getRecordComponents()) {
            String field =
                    path
                            + component
                                    .getName()
                                    .replaceAll("([A-Z])", "_$1")
                                    .toLowerCase(Locale.ROOT);
            if (component.getType().isRecord()) {
                check(type, component.getType(), field + ".");
                continue;
            }
            if (ALLOWED.containsKey(field)) {
                continue;
            }
            String leaf = field.substring(field.lastIndexOf('.') + 1);
            assertThat(List.of(leaf.split("_")))
                    .as(type + "." + field)
                    .doesNotContainAnyElementsOf(FORBIDDEN);
        }
    }
}
