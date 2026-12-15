package com.paystream.events;

import com.networknt.schema.Error;
import com.networknt.schema.Schema;
import com.networknt.schema.SchemaLocation;
import com.networknt.schema.SchemaRegistry;
import com.networknt.schema.SpecificationVersion;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Test helper: loads the released schemas and validates JSON against them (draft 2020-12). */
final class Schemas {

    static final JsonMapper JSON = JsonMapper.builder().build();
    static final String META_SCHEMA = "https://json-schema.org/draft/2020-12/schema";

    private static final SchemaRegistry REGISTRY =
            SchemaRegistry.withDefaultDialect(SpecificationVersion.DRAFT_2020_12);
    private static final Map<String, Schema> CACHE = new ConcurrentHashMap<>();

    private Schemas() {}

    static JsonNode tree(byte[] json) {
        return JSON.readTree(json);
    }

    static JsonNode node(ContractFiles.SchemaFile file) {
        return tree(file.bytes());
    }

    /** Every released revision of {@code name} v{@code version}, oldest first. */
    static List<ContractFiles.SchemaFile> revisions(String name, int version) {
        return ContractFiles.schemas().stream()
                .filter(s -> s.name().equals(name) && s.version() == version)
                .sorted(Comparator.comparingInt(ContractFiles.SchemaFile::revision))
                .toList();
    }

    static ContractFiles.SchemaFile latest(String name, int version) {
        List<ContractFiles.SchemaFile> all = revisions(name, version);
        if (all.isEmpty()) {
            throw new AssertionError("no schema released for " + name + " v" + version);
        }
        return all.getLast();
    }

    static ContractFiles.SchemaFile latestEnvelope() {
        return latest("envelope", 1);
    }

    /** Validation errors of {@code instance} against a released schema file; empty = valid. */
    static List<String> validate(ContractFiles.SchemaFile schema, JsonNode instance) {
        Schema s = CACHE.computeIfAbsent(schema.path(), p -> REGISTRY.getSchema(node(schema)));
        return messages(s.validate(instance));
    }

    /** Validation errors against a schema given as a tree (for synthetic schemas in tests). */
    static List<String> validate(JsonNode schema, JsonNode instance) {
        return messages(REGISTRY.getSchema(schema).validate(instance));
    }

    /** Errors of the schema itself against the draft 2020-12 meta-schema. */
    static List<String> validateAgainstMetaSchema(JsonNode schema) {
        Schema meta = REGISTRY.getSchema(SchemaLocation.of(META_SCHEMA));
        return messages(meta.validate(schema));
    }

    /**
     * Top-level fields of {@code instance} that the schema doesn't declare. Schemas are open on
     * purpose (old readers must accept new optional fields), so validation alone would not catch a
     * producer writing a field the contract doesn't have. This "closed-world" check does.
     */
    static List<String> undeclaredFields(JsonNode schema, JsonNode instance) {
        List<String> out = new ArrayList<>();
        undeclaredFields(schema, instance, "", out);
        return out;
    }

    /** Nested objects (Phase 7: {@code payment_method}, {@code card}) are checked the same way. */
    private static void undeclaredFields(
            JsonNode schema, JsonNode instance, String path, List<String> out) {
        JsonNode properties = schema.get("properties");
        for (String name : instance.propertyNames()) {
            if (!properties.has(name)) {
                out.add(path + name);
            } else if (instance.get(name).isObject() && properties.get(name).has("properties")) {
                undeclaredFields(properties.get(name), instance.get(name), path + name + ".", out);
            }
        }
    }

    private static List<String> messages(List<Error> errors) {
        return errors.stream().map(Error::toString).toList();
    }
}
