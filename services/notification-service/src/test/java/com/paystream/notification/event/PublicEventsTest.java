package com.paystream.notification.event;

import static org.assertj.core.api.Assertions.assertThat;

import com.networknt.schema.Schema;
import com.networknt.schema.SchemaRegistry;
import com.networknt.schema.SpecificationVersion;
import com.paystream.events.ContractFiles;
import com.paystream.events.DecodeResult;
import com.paystream.events.EventCodec;
import com.paystream.events.EventEnvelope;
import com.paystream.notification.endpoint.EventTypes;
import com.paystream.notification.event.PublicEvents.PublicEvent;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The mapper against the released contract files: every internal golden sample of a public type
 * maps to exactly the public golden sample of the same scenario, and validates against the public
 * schema. The public samples were derived independently (by hand rules, not by this class), so the
 * two agreeing is evidence, not a tautology.
 */
class PublicEventsTest {

    static final EventCodec CODEC = new EventCodec();
    static final JsonMapper JSON = JsonMapper.builder().build();
    static final SchemaRegistry SCHEMAS =
            SchemaRegistry.withDefaultDialect(SpecificationVersion.DRAFT_2020_12);

    @Test
    void everyInternalSampleOfAPublicTypeMapsToItsPublicSample() {
        List<ContractFiles.Sample> publicSamples = ContractFiles.publicSamples();
        assertThat(publicSamples).hasSizeGreaterThanOrEqualTo(EventTypes.PUBLIC.size());
        for (ContractFiles.Sample expected : publicSamples) {
            ContractFiles.Sample internal =
                    ContractFiles.samples().stream()
                            .filter(s ->
                                    s.eventType().equals(expected.eventType())
                                            && s.scenario().equals(expected.scenario()))
                            .findFirst()
                            .orElseThrow();

            PublicEvent mapped = PublicEvents.from(decode(internal.bytes())).orElseThrow();

            JsonNode body = JSON.readTree(mapped.body());
            assertThat(body).as(expected.path()).isEqualTo(JSON.readTree(expected.bytes()));
            assertThat(errors(expected.eventType(), body)).as(expected.path()).isEmpty();
            assertThat(mapped.type()).isEqualTo(expected.eventType());
            assertThat(mapped.objectId())
                    .isEqualTo(body.path("data").path("object").path("id").asString());
        }
    }

    @Test
    void theMappedTypesAreExactlyThePublicTypes() {
        Set<String> mapped =
                ContractFiles.samples().stream()
                        .map(s -> PublicEvents.from(decode(s.bytes())))
                        .flatMap(Optional::stream)
                        .map(PublicEvent::type)
                        .collect(Collectors.toSet());
        assertThat(mapped).isEqualTo(EventTypes.PUBLIC);
    }

    @Test
    void internalOnlyTypesProduceNothing() {
        for (ContractFiles.Sample s : ContractFiles.samples()) {
            if (s.eventType().equals("envelope")) {
                continue;
            }
            EventEnvelope e = decode(s.bytes());
            if (!EventTypes.PUBLIC.contains(e.eventType())) {
                assertThat(PublicEvents.from(e)).as(s.path()).isEmpty();
            }
        }
    }

    @Test
    void theBodyIsCompactAndStable() {
        ContractFiles.Sample s =
                ContractFiles.samples().stream()
                        .filter(x -> x.eventType().equals("payment.captured"))
                        .findFirst()
                        .orElseThrow();
        byte[] once = PublicEvents.from(decode(s.bytes())).orElseThrow().body();
        byte[] twice = PublicEvents.from(decode(s.bytes())).orElseThrow().body();
        assertThat(once).isEqualTo(twice); // the bytes we sign must be reproducible
        assertThat(new String(once, java.nio.charset.StandardCharsets.UTF_8))
                .startsWith("{\"id\":\"evt_")
                .doesNotContain("\n");
    }

    static EventEnvelope decode(byte[] bytes) {
        return switch (CODEC.decode(bytes)) {
            case DecodeResult.Decoded d -> d.envelope();
            default -> throw new AssertionError("sample does not decode");
        };
    }

    static List<String> errors(String type, JsonNode body) {
        ContractFiles.SchemaFile file =
                ContractFiles.publicSchemas().stream()
                        .filter(f -> f.name().equals(type))
                        .reduce((a, b) -> a.revision() > b.revision() ? a : b)
                        .orElseThrow();
        Schema schema = SCHEMAS.getSchema(JSON.readTree(file.bytes()));
        return schema.validate(body).stream().map(Object::toString).toList();
    }
}
