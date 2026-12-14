package com.paystream.events;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.node.ObjectNode;

/**
 * Tolerant where compatibility needs it (CompatibilityTest), strict everywhere else: anything that
 * isn't a well-formed event becomes {@link DecodeResult.Malformed}, never an exception.
 */
class EventCodecTest {

    private final EventCodec codec = new EventCodec();

    @ParameterizedTest
    @ValueSource(strings = {"", "not json", "[1,2]", "\"text\"", "42", "null", "{\"event_type\":"})
    void garbageIsMalformed(String text) {
        assertThat(codec.decode(text.getBytes(StandardCharsets.UTF_8)))
                .isInstanceOf(DecodeResult.Malformed.class);
    }

    @Test
    void nullAndOversizedMessagesAreMalformed() {
        assertThat(codec.decode(null)).isInstanceOf(DecodeResult.Malformed.class);
        assertThat(codec.decode(new byte[EventCodec.MAX_EVENT_BYTES + 1]))
                .isEqualTo(new DecodeResult.Malformed("message larger than 1048576 bytes"));
    }

    @Test
    void trailingContentIsMalformed() {
        byte[] sample = sample();
        byte[] withTrailer = (new String(sample, StandardCharsets.UTF_8) + " {}").getBytes();
        assertThat(codec.decode(withTrailer)).isInstanceOf(DecodeResult.Malformed.class);
    }

    @Test
    void duplicateKeysAreMalformed() {
        // Two readers could disagree on which "amount" wins; refuse to guess.
        String text = new String(sample(), StandardCharsets.UTF_8);
        String dup = text.replace("\"amount\": 125000", "\"amount\": 125000, \"amount\": 1");
        assertThat(dup).isNotEqualTo(text);
        assertThat(codec.decode(dup.getBytes(StandardCharsets.UTF_8)))
                .isInstanceOf(DecodeResult.Malformed.class);
    }

    @Test
    void missingEventTypeOrVersionIsMalformed() {
        ObjectNode noType = tree();
        noType.remove("event_type");
        ObjectNode textVersion = tree();
        textVersion.put("event_version", "1");
        ObjectNode fractionalVersion = tree();
        fractionalVersion.put("event_version", 1.5);

        assertThat(codec.decode(bytes(noType))).isInstanceOf(DecodeResult.Malformed.class);
        assertThat(codec.decode(bytes(textVersion))).isInstanceOf(DecodeResult.Malformed.class);
        assertThat(codec.decode(bytes(fractionalVersion)))
                .isInstanceOf(DecodeResult.Malformed.class);
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "event_id",
                "aggregate_type",
                "aggregate_id",
                "aggregate_version",
                "merchant_id",
                "livemode",
                "occurred_at",
                "producer",
                "correlation_id",
                "causation_id",
                "data"
            })
    void everyEnvelopeFieldMustBePresent(String field) {
        ObjectNode event = tree();
        event.remove(field);
        assertThat(codec.decode(bytes(event)))
                .as("without " + field)
                .isInstanceOf(DecodeResult.Malformed.class);
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "payment_id",
                "status",
                "amount",
                "currency",
                "cancellation_reason",
                "cancelled_at"
            })
    void everyRequiredDataFieldMustBePresentAndNotNull(String field) {
        ObjectNode missing = tree();
        ((ObjectNode) missing.get("data")).remove(field);
        ObjectNode nulled = tree();
        ((ObjectNode) nulled.get("data")).putNull(field);

        assertThat(codec.decode(bytes(missing))).isInstanceOf(DecodeResult.Malformed.class);
        assertThat(codec.decode(bytes(nulled))).isInstanceOf(DecodeResult.Malformed.class);
    }

    @Test
    void typesAreNotCoerced() {
        ObjectNode stringAmount = tree();
        ((ObjectNode) stringAmount.get("data")).put("amount", "125000");
        ObjectNode decimalAmount = tree();
        ((ObjectNode) decimalAmount.get("data")).put("amount", 1250.5);
        ObjectNode stringLivemode = tree();
        stringLivemode.put("livemode", "false");

        assertThat(codec.decode(bytes(stringAmount))).isInstanceOf(DecodeResult.Malformed.class);
        assertThat(codec.decode(bytes(decimalAmount))).isInstanceOf(DecodeResult.Malformed.class);
        assertThat(codec.decode(bytes(stringLivemode))).isInstanceOf(DecodeResult.Malformed.class);
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "2026-12-14T10:15:31Z", // no fraction
                "2026-12-14T10:15:31.4Z", // 1 digit
                "2026-12-14T10:15:31.402123Z", // micros
                "2026-12-14T15:45:31.402+05:30", // not UTC
                "2026-12-14 10:15:31.402Z"
            })
    void timestampsNeedExactlyThreeFractionalDigitsInUtc(String timestamp) {
        ObjectNode event = tree();
        event.put("occurred_at", timestamp);
        assertThat(codec.decode(bytes(event))).isInstanceOf(DecodeResult.Malformed.class);
    }

    @Test
    void invalidValuesInsideTheEnvelopeAreMalformedWithAReason() {
        ObjectNode event = tree();
        event.put("merchant_id", "mer_123");

        assertThat(codec.decode(bytes(event)))
                .isEqualTo(new DecodeResult.Malformed("merchant_id: ID has an invalid length"));
    }

    @Test
    void anAmountAboveWhatJavaScriptCanHoldIsMalformed() {
        ObjectNode event = tree();
        ((ObjectNode) event.get("data")).put("amount", Fields.MAX_SAFE_INTEGER + 1);
        assertThat(codec.decode(bytes(event))).isInstanceOf(DecodeResult.Malformed.class);
    }

    private static byte[] sample() {
        return ContractFiles.samples().stream()
                .filter(s -> s.eventType().equals("payment.cancelled"))
                .findFirst()
                .orElseThrow()
                .bytes();
    }

    private static ObjectNode tree() {
        return (ObjectNode) Schemas.tree(sample());
    }

    private static byte[] bytes(ObjectNode node) {
        return Schemas.JSON.writeValueAsBytes(node);
    }
}
