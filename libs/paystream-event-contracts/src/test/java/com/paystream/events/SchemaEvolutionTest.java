package com.paystream.events;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * The §2.6 table, row by row. Each forbidden change must be caught, or the compatibility test would
 * pass vacuously.
 */
class SchemaEvolutionTest {

    private static final String BASE =
            """
            {
              "$schema": "https://json-schema.org/draft/2020-12/schema",
              "type": "object",
              "required": ["payment_id", "amount", "status"],
              "properties": {
                "payment_id": {"type": "string", "maxLength": 64},
                "amount": {"type": "integer", "minimum": 1, "description": "minor units"},
                "status": {"type": "string", "enum": ["CREATED", "CANCELLED"]},
                "note": {"type": "string"}
              }
            }
            """;

    @Test
    void identicalSchemaIsCompatible() {
        assertThat(SchemaEvolution.violations(base(), base())).isEmpty();
    }

    @Test
    void addingAnOptionalFieldIsCompatible() {
        ObjectNode next = base();
        props(next).putObject("cancelled_by").put("type", "string");
        assertThat(SchemaEvolution.violations(base(), next)).isEmpty();
    }

    @Test
    void addingAnEnumValueOrChangingADescriptionIsCompatible() {
        ObjectNode next = base();
        ((ArrayNode) props(next).get("status").get("enum")).add("EXPIRED");
        ((ObjectNode) props(next).get("amount")).put("description", "minor units (paise, cents)");
        assertThat(SchemaEvolution.violations(base(), next)).isEmpty();
    }

    @Test
    void addingARequiredFieldIsCaught() {
        ObjectNode next = base();
        props(next).putObject("fee").put("type", "integer");
        ((ArrayNode) next.get("required")).add("fee");
        assertThat(SchemaEvolution.violations(base(), next))
                .containsExactly("new required field 'fee' required");
    }

    @Test
    void removingOrRenamingAFieldIsCaught() {
        ObjectNode next = base();
        props(next).set("amount_minor", props(next).get("amount"));
        props(next).remove("amount");
        ((ArrayNode) next.get("required")).remove(1);
        ((ArrayNode) next.get("required")).add("amount_minor");
        assertThat(SchemaEvolution.violations(base(), next))
                .contains("removed or renamed field 'amount'");
    }

    @Test
    void changingATypeOrUnitIsCaught() {
        ObjectNode next = base();
        ((ObjectNode) props(next).get("amount")).put("type", "number");
        assertThat(SchemaEvolution.violations(base(), next))
                .containsExactly("field 'amount': definition changed (type, format or constraint)");
    }

    @Test
    void tighteningOrLooseningAConstraintIsCaught() {
        ObjectNode tighter = base();
        ((ObjectNode) props(tighter).get("payment_id")).put("maxLength", 32);
        ObjectNode looser = base();
        ((ObjectNode) props(looser).get("payment_id")).put("maxLength", 128);
        assertThat(SchemaEvolution.violations(base(), tighter)).hasSize(1);
        assertThat(SchemaEvolution.violations(base(), looser)).hasSize(1);
    }

    @Test
    void removingAnEnumValueIsCaught() {
        ObjectNode next = base();
        ((ObjectNode) props(next).get("status")).putArray("enum").add("CREATED");
        assertThat(SchemaEvolution.violations(base(), next))
                .containsExactly("field 'status': enum value removed");
    }

    @Test
    void makingAFieldOptionalOrRequiredIsCaught() {
        ObjectNode optional = base();
        ((ArrayNode) optional.get("required")).remove(2);
        ObjectNode required = base();
        ((ArrayNode) required.get("required")).add("note");
        assertThat(SchemaEvolution.violations(base(), optional))
                .containsExactly("field 'status' is no longer required");
        assertThat(SchemaEvolution.violations(base(), required))
                .containsExactly("made existing field 'note' required");
    }

    @Test
    void closingTheSchemaIsCaught() {
        ObjectNode next = base();
        next.put("additionalProperties", false); // old readers could no longer accept new fields
        assertThat(SchemaEvolution.violations(base(), next))
                .containsExactly("schema keyword 'additionalProperties' changed");
    }

    private static ObjectNode base() {
        return (ObjectNode) Schemas.JSON.readTree(BASE);
    }

    private static ObjectNode props(JsonNode schema) {
        return (ObjectNode) schema.get("properties");
    }

    // --- Phase 9b: the operation word list inside a request-id pattern ------------------------

    private static final String IDS = "^pay_[0-7][0-9A-HJKMNP-TV-Z]{25}:(%s):[1-9][0-9]{0,8}$";

    @Test
    void theOperationWordListMayGainAWordLikeAnEnum() {
        assertThat(
                        SchemaEvolution.wordListGrowth(
                                IDS.formatted("authorize|capture|void"),
                                IDS.formatted("authorize|capture|void|refund")))
                .isEmpty();
    }

    @Test
    void anythingElseInAPatternStillNeedsANewVersion() {
        assertThat(
                        SchemaEvolution.wordListGrowth(
                                IDS.formatted("authorize|capture|void"),
                                IDS.formatted("authorize|capture")))
                .isEqualTo("pattern word removed");
        // the rest of the pattern changed too: not this rule's business
        assertThat(
                        SchemaEvolution.wordListGrowth(
                                IDS.formatted("authorize|capture|void"),
                                IDS.formatted("authorize|capture|void|refund")
                                        .replace("{0,8}", "{0,9}")))
                .isNull();
        assertThat(SchemaEvolution.wordListGrowth("^[a-z]{3}$", "^[a-z]{4}$")).isNull();
        // two lists: which one is the enum? Refused rather than guessed.
        assertThat(SchemaEvolution.wordListGrowth("^(a|b):(c|d)$", "^(a|b|e):(c|d)$")).isNull();
    }
}
