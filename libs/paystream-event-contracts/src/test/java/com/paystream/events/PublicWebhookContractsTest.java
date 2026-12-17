package com.paystream.events;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/**
 * The public webhook contract (Phase 10, design §2.3): the bodies merchants receive. A separate
 * shape from the internal events, so internal refactors don't break merchants.
 */
class PublicWebhookContractsTest {

    /** The 10 public types of P10-3. Adding one is compatible; removing one is not. */
    static final Set<String> PUBLIC_TYPES =
            Set.of(
                    "payment.authorized",
                    "payment.captured",
                    "payment.declined",
                    "payment.failed",
                    "payment.cancelled",
                    "payment.expired",
                    "payment.outcome_unknown",
                    "payment.capture_failed",
                    "refund.succeeded",
                    "refund.failed");

    @Test
    void everyPublicTypeHasASchema() {
        assertThat(ContractFiles.publicSchemas().stream().map(ContractFiles.SchemaFile::name))
                .containsExactlyInAnyOrderElementsOf(PUBLIC_TYPES);
    }

    @Test
    void theSchemasAreValidDraft202012() {
        for (ContractFiles.SchemaFile s : ContractFiles.publicSchemas()) {
            assertThat(Schemas.validateAgainstMetaSchema(Schemas.node(s))).as(s.path()).isEmpty();
            assertThat(Schemas.node(s).path("$id").asString())
                    .isEqualTo("urn:paystream:webhook:" + s.name() + ":v" + s.version());
        }
    }

    @Test
    void everySampleMatchesItsSchemaAndIsTheSameEventAsAnInternalSample() {
        List<ContractFiles.Sample> samples = ContractFiles.publicSamples();
        assertThat(
                        samples.stream()
                                .map(ContractFiles.Sample::eventType)
                                .collect(Collectors.toSet()))
                .as("every public type has at least one sample")
                .containsExactlyInAnyOrderElementsOf(PUBLIC_TYPES);
        for (ContractFiles.Sample sample : samples) {
            JsonNode body = Schemas.tree(sample.bytes());
            ContractFiles.SchemaFile schema =
                    ContractFiles.publicSchemas().stream()
                            .filter(s ->
                                    s.name().equals(sample.eventType())
                                            && s.version() == sample.version())
                            .reduce((a, b) -> a.revision() > b.revision() ? a : b)
                            .orElseThrow();
            assertThat(Schemas.validate(schema, body)).as(sample.path()).isEmpty();
            assertThat(body.path("type").asString()).isEqualTo(sample.eventType());

            // derived from the internal sample with the same type and scenario (the mapper test
            // in notification-service checks the pair)
            ContractFiles.Sample internal =
                    ContractFiles.samples().stream()
                            .filter(s ->
                                    s.eventType().equals(sample.eventType())
                                            && s.scenario().equals(sample.scenario()))
                            .findFirst()
                            .orElseThrow(() -> new AssertionError("no internal " + sample.path()));
            JsonNode source = Schemas.tree(internal.bytes());
            assertThat(body.path("id").asString()).isEqualTo(source.path("event_id").asString());
            assertThat(body.path("data").path("object_version").asLong())
                    .isEqualTo(source.path("aggregate_version").asLong());
        }
    }

    @Test
    void noInternalDetailLeaks() {
        // §2.3: no internal envelope fields, no acquirer request ids, no merchant id. (A failure
        // code like "acquirer_unreachable" is public: GET /v1/payments shows the same value.)
        for (ContractFiles.Sample sample : ContractFiles.publicSamples()) {
            String text = new String(sample.bytes(), java.nio.charset.StandardCharsets.UTF_8);
            assertThat(text)
                    .as(sample.path())
                    .doesNotContain("\"producer\"")
                    .doesNotContain("\"correlation_id\"")
                    .doesNotContain("\"causation_id\"")
                    .doesNotContain("\"acquirer_request_id\"")
                    .doesNotContain("\"payment_status\"")
                    .doesNotContain("\"merchant_id\"")
                    .doesNotContain("req_")
                    .doesNotContain("mer_");
        }
    }
}
