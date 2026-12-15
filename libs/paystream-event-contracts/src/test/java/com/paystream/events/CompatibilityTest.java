package com.paystream.events;

import static org.assertj.core.api.Assertions.assertThat;

import com.paystream.events.payment.CancellationReason;
import com.paystream.events.payment.PaymentCancelledV1;
import com.paystream.events.payment.PaymentStatus;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Exit criterion "schema compatibility" (§2.6, §2.10).
 *
 * <p>These tests compare the current code with FROZEN files from earlier releases, never code with
 * code: in a monorepo both sides compile against the same library, so a rename would compile
 * cleanly everywhere and still break a rolling deploy or a replay.
 */
class CompatibilityTest {

    private final EventCodec codec = new EventCodec();

    static Stream<ContractFiles.Sample> allReleasedSamples() {
        return ContractFiles.samples().stream();
    }

    // --- (a) backward: new reader, old writer (t2 and t3 in §2.6) -----------------------------

    @ParameterizedTest(name = "{0}")
    @MethodSource("allReleasedSamples")
    void currentReaderDecodesEverySampleEverReleased(ContractFiles.Sample sample) {
        assertThat(codec.decode(sample.bytes())).isInstanceOf(DecodeResult.Decoded.class);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("allReleasedSamples")
    void latestSchemaAcceptsEverySampleEverReleased(ContractFiles.Sample sample) {
        JsonNode data = Schemas.tree(sample.bytes()).get("data");
        assertThat(Schemas.validate(Schemas.latest(sample.eventType(), sample.version()), data))
                .isEmpty();
    }

    // --- (b) forward: old reader, new writer (t1 in §2.6) --------------------------------------

    @ParameterizedTest
    @EnumSource(EventType.class)
    void whatWeWriteTodayIsValidForEveryReleasedRevision(EventType type) {
        JsonNode data = Schemas.tree(codec.encode(Fixtures.envelope(type))).get("data");
        for (var revision : Schemas.revisions(type.type(), type.version())) {
            assertThat(Schemas.validate(revision, data)).as(revision.path()).isEmpty();
        }
    }

    // --- (c) tolerant reader --------------------------------------------------------------------

    @Test
    void unknownFieldsAnywhereAreIgnored() {
        ObjectNode event = cancelledSample();
        event.put("partition_hint", 7);
        ((ObjectNode) event.get("data")).put("refund_policy", "flexible");
        ((ObjectNode) event.get("data")).putObject("acquirer").put("name", "simulator");

        DecodeResult result = codec.decode(bytes(event));

        assertThat(result).isInstanceOf(DecodeResult.Decoded.class);
        var data = (PaymentCancelledV1) ((DecodeResult.Decoded) result).envelope().data();
        assertThat(data.amount()).isEqualTo(125_000);
    }

    @Test
    void unknownEnumValuesBecomeUnknownInsteadOfFailing() {
        ObjectNode event = cancelledSample();
        ((ObjectNode) event.get("data")).put("status", "PARTIALLY_CAPTURED");
        ((ObjectNode) event.get("data")).put("cancellation_reason", "merchant_closed");

        DecodeResult result = codec.decode(bytes(event));

        var data = (PaymentCancelledV1) ((DecodeResult.Decoded) result).envelope().data();
        assertThat(data.status()).isEqualTo(PaymentStatus.UNKNOWN);
        assertThat(data.cancellationReason()).isEqualTo(CancellationReason.UNKNOWN);
    }

    @Test
    void unknownEventTypeOrNewerVersionIsSkippableNotMalformed() {
        ObjectNode future = cancelledSample();
        future.put("event_version", 2);
        ObjectNode other = cancelledSample();
        other.put("event_type", "payment.partially_captured");

        assertThat(codec.decode(bytes(future)))
                .isEqualTo(new DecodeResult.Unknown("payment.cancelled", 2));
        assertThat(codec.decode(bytes(other)))
                .isEqualTo(new DecodeResult.Unknown("payment.partially_captured", 1));
    }

    @Test
    void writersNeverEmitUnknown() {
        var payload =
                new PaymentCancelledV1(
                        Fixtures.PAYMENT,
                        PaymentStatus.UNKNOWN,
                        100,
                        "INR",
                        CancellationReason.DUPLICATE,
                        Fixtures.NOW,
                        null);
        EventEnvelope envelope = Fixtures.envelope(payload);

        org.assertj.core.api.Assertions.assertThatThrownBy(() -> codec.encode(envelope))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("status must not be UNKNOWN");
    }

    // --- (d) released revisions only evolve compatibly ------------------------------------------

    @Test
    void consecutiveReleasedRevisionsAreCompatible() {
        List<String> problems = new ArrayList<>();
        var byName = new java.util.TreeMap<String, List<ContractFiles.SchemaFile>>();
        for (var s : ContractFiles.schemas()) {
            byName.computeIfAbsent(s.name() + " v" + s.version(), k -> new ArrayList<>()).add(s);
        }
        byName.forEach((name, files) -> {
            files.sort(java.util.Comparator.comparingInt(ContractFiles.SchemaFile::revision));
            for (int i = 0; i < files.size(); i++) {
                assertThat(files.get(i).revision()).as(name + " revisions").isEqualTo(i + 1);
                if (i > 0) {
                    for (String v :
                            SchemaEvolution.violations(
                                    Schemas.node(files.get(i - 1)), Schemas.node(files.get(i)))) {
                        problems.add(files.get(i).path() + ": " + v);
                    }
                }
            }
        });
        assertThat(problems).isEmpty();
    }

    /**
     * The whole §2.6 story on a simulated r2 of payment.cancelled that adds an optional field: the
     * checker accepts it, an old reader (r1 schema, today's codec) accepts the new message, and the
     * new schema accepts the old message.
     */
    @Test
    void addingAnOptionalFieldWorksInBothDirections() {
        var r1 = Schemas.latest("payment.cancelled", 1);
        ObjectNode r2 = (ObjectNode) Schemas.node(r1).deepCopy();
        ((ObjectNode) r2.get("properties"))
                .putObject("cancelled_by")
                .put("type", "string")
                .put("description", "new optional field");

        ObjectNode newMessage = cancelledSample();
        ((ObjectNode) newMessage.get("data")).put("cancelled_by", "dashboard");
        JsonNode oldMessage = cancelledSample();

        assertThat(SchemaEvolution.violations(Schemas.node(r1), r2)).isEmpty();
        assertThat(Schemas.validate(r1, newMessage.get("data")))
                .isEmpty(); // old reader, new writer
        assertThat(codec.decode(bytes(newMessage))).isInstanceOf(DecodeResult.Decoded.class);
        assertThat(Schemas.validate(r2, oldMessage.get("data")))
                .isEmpty(); // new reader, old writer
    }

    private static ObjectNode cancelledSample() {
        var sample =
                ContractFiles.samples().stream()
                        .filter(s -> s.eventType().equals("payment.cancelled"))
                        .findFirst()
                        .orElseThrow();
        return (ObjectNode) Schemas.tree(sample.bytes());
    }

    private static byte[] bytes(JsonNode node) {
        return Schemas.JSON.writeValueAsBytes(node);
    }
}
