package com.paystream.events;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Checks that a new revision of a schema is a compatible change of the previous one (§2.6).
 *
 * <p>The rule is deliberately simple and conservative, because "is this JSON Schema change safe?"
 * is undecidable in general:
 *
 * <ul>
 *   <li>every existing property stays, with an <b>identical</b> definition (only {@code
 *       description} may change, and an {@code enum} may gain values);
 *   <li>the {@code required} list stays exactly the same (so new properties are optional);
 *   <li>every other keyword of the schema stays identical.
 * </ul>
 *
 * Anything else, including loosening a constraint, needs a new version. Loosening is rejected too:
 * an old reader that enforces the tighter constraint would reject the new values.
 *
 * <p>One narrow exception (Phase 9b): a {@code pattern} may gain words in its one <b>word list</b>
 * {@code (a|b|c)}, everything else in it unchanged. That list is an enum written inside a string:
 * the operation in {@code <payment_id>:<operation>:<attempt>}. Its readers were built to accept
 * words they don't know ({@code AcquirerRequestIds.check} with operation UNKNOWN), exactly as they
 * map an unknown enum value to UNKNOWN, so it may grow like an enum. Removing a word is still a
 * breaking change.
 */
final class SchemaEvolution {

    private static final Set<String> FREE_TOP_LEVEL =
            Set.of("properties", "required", "description");

    private SchemaEvolution() {}

    /** Human-readable violations; empty means {@code next} may be released as a new revision. */
    static List<String> violations(JsonNode previous, JsonNode next) {
        List<String> out = new ArrayList<>();
        JsonNode oldProps = previous.path("properties");
        JsonNode newProps = next.path("properties");
        for (String name : oldProps.propertyNames()) {
            if (!newProps.has(name)) {
                out.add("removed or renamed field '" + name + "'");
                continue;
            }
            String change = definitionChange(oldProps.get(name), newProps.get(name));
            if (change != null) {
                out.add("field '" + name + "': " + change);
            }
        }
        Set<String> oldRequired = strings(previous.path("required"));
        Set<String> newRequired = strings(next.path("required"));
        for (String name : newRequired) {
            if (!oldRequired.contains(name)) {
                out.add(
                        (oldProps.has(name) ? "made existing field '" : "new required field '")
                                + name
                                + "' required");
            }
        }
        for (String name : oldRequired) {
            if (!newRequired.contains(name)) {
                out.add("field '" + name + "' is no longer required");
            }
        }
        Set<String> keywords = new HashSet<>(previous.propertyNames());
        keywords.addAll(next.propertyNames());
        for (String keyword : keywords) {
            if (!FREE_TOP_LEVEL.contains(keyword)
                    && !java.util.Objects.equals(previous.get(keyword), next.get(keyword))) {
                out.add("schema keyword '" + keyword + "' changed");
            }
        }
        return out;
    }

    private static String definitionChange(JsonNode before, JsonNode after) {
        ObjectNode a = withoutDescription(before);
        ObjectNode b = withoutDescription(after);
        if (a.equals(b)) {
            return null;
        }
        if (a.has("enum") && b.has("enum")) {
            Set<String> oldValues = strings(a.get("enum"));
            Set<String> newValues = strings(b.get("enum"));
            a.remove("enum");
            b.remove("enum");
            if (a.equals(b)) {
                return newValues.containsAll(oldValues) ? null : "enum value removed";
            }
        }
        if (a.has("pattern") && b.has("pattern")) {
            String grown = wordListGrowth(a.get("pattern").asString(), b.get("pattern").asString());
            a.remove("pattern");
            b.remove("pattern");
            if (a.equals(b) && grown != null) {
                return grown.isEmpty() ? null : grown;
            }
        }
        return "definition changed (type, format or constraint)";
    }

    private static final java.util.regex.Pattern WORD_LIST =
            java.util.regex.Pattern.compile("\\(([a-z]+(?:\\|[a-z]+)*)\\)");

    /**
     * @return "" when {@code after} only adds words to the single word list of {@code before}, a
     *     violation when it removes one, null when the patterns differ in any other way
     */
    static String wordListGrowth(String before, String after) {
        var m1 = WORD_LIST.matcher(before);
        var m2 = WORD_LIST.matcher(after);
        if (!m1.find() || !m2.find()) {
            return null;
        }
        boolean oneListEach = !m1.find() && !m2.find();
        m1.reset().find();
        m2.reset().find();
        if (!oneListEach
                || !before.substring(0, m1.start()).equals(after.substring(0, m2.start()))
                || !before.substring(m1.end()).equals(after.substring(m2.end()))) {
            return null;
        }
        Set<String> oldWords = Set.of(m1.group(1).split("\\|"));
        Set<String> newWords = Set.of(m2.group(1).split("\\|"));
        return newWords.containsAll(oldWords) ? "" : "pattern word removed";
    }

    private static ObjectNode withoutDescription(JsonNode node) {
        ObjectNode copy = (ObjectNode) node.deepCopy();
        copy.remove("description");
        return copy;
    }

    private static Set<String> strings(JsonNode array) {
        Set<String> out = new HashSet<>();
        array.forEach(n -> out.add(n.asString()));
        return out;
    }
}
