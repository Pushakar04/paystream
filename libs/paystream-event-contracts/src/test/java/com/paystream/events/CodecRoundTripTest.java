package com.paystream.events;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.stream.Stream;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import tools.jackson.databind.JsonNode;

/** Exit criterion "round-trip" (library half; the broker half is PR 5b). */
class CodecRoundTripTest {

    private final EventCodec codec = new EventCodec();

    static Stream<ContractFiles.Sample> currentSamples() {
        return ContractFiles.samples().stream()
                .filter(s -> s.revision() == Schemas.latest(s.eventType(), s.version()).revision());
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("currentSamples")
    void sampleDecodesAndReEncodesToTheSameJson(ContractFiles.Sample sample) {
        DecodeResult result = codec.decode(sample.bytes());

        assertThat(result).isInstanceOf(DecodeResult.Decoded.class);
        EventEnvelope envelope = ((DecodeResult.Decoded) result).envelope();
        assertThat(envelope.type().type()).isEqualTo(sample.eventType());
        assertThat(envelope.data()).isInstanceOf(envelope.type().payloadClass());
        // Tree equality: same fields and values, key order and whitespace don't matter.
        assertThat(Schemas.tree(codec.encode(envelope))).isEqualTo(Schemas.tree(sample.bytes()));
    }

    @ParameterizedTest
    @EnumSource(EventType.class)
    void whatJavaProducersWriteMatchesTheContract(EventType type) {
        EventEnvelope envelope = Fixtures.envelope(type);
        JsonNode written = Schemas.tree(codec.encode(envelope));
        var envelopeSchema = Schemas.latestEnvelope();
        var dataSchema = Schemas.latest(type.type(), type.version());

        assertThat(Schemas.validate(envelopeSchema, written)).isEmpty();
        assertThat(Schemas.validate(dataSchema, written.get("data"))).isEmpty();
        assertThat(Schemas.undeclaredFields(Schemas.node(envelopeSchema), written)).isEmpty();
        assertThat(Schemas.undeclaredFields(Schemas.node(dataSchema), written.get("data")))
                .isEmpty();
    }

    @ParameterizedTest
    @EnumSource(EventType.class)
    void encodeThenDecodeGivesAnEqualEnvelope(EventType type) {
        EventEnvelope envelope = Fixtures.envelope(type);

        DecodeResult result = codec.decode(codec.encode(envelope));

        assertThat(result).isEqualTo(new DecodeResult.Decoded(envelope));
    }

    @ParameterizedTest
    @EnumSource(EventType.class)
    void timestampsAreWrittenWithExactlyThreeFractionalDigits(EventType type) {
        // Fixtures use 10:15:30.123456Z (micros). Wire: .123Z. And a whole second keeps ".000".
        JsonNode written = Schemas.tree(codec.encode(Fixtures.envelope(type)));
        assertThat(written.get("occurred_at").asString()).isEqualTo("2026-12-14T10:15:30.123Z");
    }
}
