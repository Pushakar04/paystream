package com.paystream.events;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Arrays;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import tools.jackson.databind.JsonNode;

/** The three artefacts of §2.4 (schema, record, samples) describe the same contract. */
class SchemaSampleAgreementTest {

    static Stream<ContractFiles.SchemaFile> schemas() {
        return ContractFiles.schemas().stream();
    }

    static Stream<ContractFiles.Sample> samples() {
        return ContractFiles.samples().stream();
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("schemas")
    void everySchemaIsAValidDraft202012Schema(ContractFiles.SchemaFile schema) {
        JsonNode node = Schemas.node(schema);
        assertThat(Schemas.validateAgainstMetaSchema(node)).isEmpty();
        assertThat(node.path("$schema").asString()).isEqualTo(Schemas.META_SCHEMA);
        assertThat(node.path("type").asString()).isEqualTo("object");
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("samples")
    void everySampleMatchesItsSchemasAndDeclaresNothingExtra(ContractFiles.Sample sample) {
        JsonNode envelope = Schemas.tree(sample.bytes());
        JsonNode data = envelope.get("data");
        var envelopeSchema = Schemas.latestEnvelope();
        var ownRevision =
                Schemas.revisions(sample.eventType(), sample.version()).stream()
                        .filter(s -> s.revision() == sample.revision())
                        .findFirst()
                        .orElseThrow(() -> new AssertionError("no schema revision for " + sample));

        assertThat(envelope.path("event_type").asString()).isEqualTo(sample.eventType());
        assertThat(envelope.path("event_version").asInt()).isEqualTo(sample.version());
        assertThat(Schemas.validate(envelopeSchema, envelope)).isEmpty();
        assertThat(Schemas.validate(ownRevision, data)).isEmpty();
        assertThat(Schemas.undeclaredFields(Schemas.node(envelopeSchema), envelope)).isEmpty();
        assertThat(Schemas.undeclaredFields(Schemas.node(ownRevision), data)).isEmpty();
    }

    /** Guards against a vacuous pass: the validators above must be able to say no. */
    @Test
    void theValidatorsCanFail() {
        JsonNode broken = Schemas.JSON.readTree("{\"type\": 5, \"required\": \"x\"}");
        assertThat(Schemas.validateAgainstMetaSchema(broken)).isNotEmpty();

        var sample = ContractFiles.samples().getFirst();
        var envelope = (tools.jackson.databind.node.ObjectNode) Schemas.tree(sample.bytes());
        envelope.put("merchant_id", "mer_lowercase0000000000000000");
        envelope.put("occurred_at", "2026-12-14T10:15:31Z");
        envelope.put("livemode", "false");
        assertThat(Schemas.validate(Schemas.latestEnvelope(), envelope))
                .anyMatch(m -> m.startsWith("/merchant_id"))
                .anyMatch(m -> m.startsWith("/occurred_at"))
                .anyMatch(m -> m.startsWith("/livemode"));

        envelope.put("smuggled", 1);
        assertThat(Schemas.undeclaredFields(Schemas.node(Schemas.latestEnvelope()), envelope))
                .containsExactly("smuggled");
    }

    @Test
    void theEnvelopeSchemaTiesLivemodeToTheAggregateType() {
        var merchantSample =
                ContractFiles.samples().stream()
                        .filter(s -> s.eventType().equals("merchant.registered"))
                        .findFirst()
                        .orElseThrow();
        var withLivemode =
                (tools.jackson.databind.node.ObjectNode) Schemas.tree(merchantSample.bytes());
        withLivemode.put("livemode", false);
        var payment =
                (tools.jackson.databind.node.ObjectNode)
                        Schemas.tree(
                                ContractFiles.samples().stream()
                                        .filter(s -> s.eventType().equals("payment.expired"))
                                        .findFirst()
                                        .orElseThrow()
                                        .bytes());
        payment.putNull("livemode");

        assertThat(Schemas.validate(Schemas.latestEnvelope(), withLivemode)).isNotEmpty();
        assertThat(Schemas.validate(Schemas.latestEnvelope(), payment)).isNotEmpty();
    }

    @Test
    void everyEventTypeHasASchemaAndAtLeastOneSample() {
        for (EventType type : EventType.values()) {
            assertThat(Schemas.revisions(type.type(), type.version()))
                    .as("schema for " + type)
                    .isNotEmpty();
            assertThat(ContractFiles.samples())
                    .as("samples for " + type)
                    .anyMatch(s ->
                            s.eventType().equals(type.type()) && s.version() == type.version());
        }
    }

    @Test
    void everySchemaBelongsToAKnownEventTypeOrTheEnvelope() {
        assertThat(ContractFiles.schemas())
                .allSatisfy(s ->
                        assertThat(
                                        s.name().equals("envelope")
                                                || EventType.find(s.name(), s.version())
                                                        .isPresent())
                                .as(s.path())
                                .isTrue());
    }

    @Test
    void schemaRequiredListMatchesTheRecordComponents() {
        // Every record component is @JsonProperty(required = true) today; a future optional field
        // will be a component WITHOUT that flag, and this test will need to learn the difference.
        for (EventType type : EventType.values()) {
            JsonNode schema = Schemas.node(Schemas.latest(type.type(), type.version()));
            var components =
                    Arrays.stream(type.payloadClass().getRecordComponents())
                            .map(c -> snake(c.getName()))
                            .toList();
            var declared = schema.get("properties").propertyNames();
            assertThat(declared)
                    .as(type + " properties")
                    .containsExactlyInAnyOrderElementsOf(components);
        }
    }

    private static String snake(String camel) {
        return camel.replaceAll("([A-Z])", "_$1").toLowerCase(java.util.Locale.ROOT);
    }
}
