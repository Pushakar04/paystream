package com.paystream.payment.idempotency;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Map;
import java.util.TreeMap;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.StringNode;

/**
 * Detects "same key, different request" (design §2.5): {@code SHA-256("method" \n "path" \n
 * canonical JSON)}, with method and path written as JSON strings.
 *
 * <p>Canonical means two requests that mean the same thing hash the same: object properties sorted,
 * no whitespace, {@code null} treated as absent. The input is the parsed request DTO, not raw
 * bytes, so formatting and property order never matter. Defaults are <i>not</i> applied: omitting
 * {@code capture_method} and sending {@code "AUTOMATIC"} differ, which at worst costs the client an
 * understandable 422, never a wrong replay.
 */
public final class RequestFingerprint {

    private RequestFingerprint() {}

    /**
     * @param body the parsed request as a tree; {@code null} (no body) is the same as {@code {}}
     */
    public static String of(String method, String path, JsonNode body) {
        // Each part is JSON-quoted, so a newline inside the path can't shift the field boundaries.
        StringBuilder canonical =
                new StringBuilder(quote(method)).append('\n').append(quote(path)).append('\n');
        if (body == null || body.isNull() || body.isMissingNode()) {
            canonical.append("{}");
        } else {
            write(body, canonical);
        }
        return sha256(canonical.toString());
    }

    static void write(JsonNode node, StringBuilder out) {
        if (node.isObject()) {
            Map<String, JsonNode> sorted = new TreeMap<>();
            node.properties()
                    .forEach(e -> {
                        if (!e.getValue().isNull() && !e.getValue().isMissingNode()) {
                            sorted.put(e.getKey(), e.getValue());
                        }
                    });
            out.append('{');
            boolean first = true;
            for (Map.Entry<String, JsonNode> e : sorted.entrySet()) {
                if (!first) {
                    out.append(',');
                }
                first = false;
                out.append(quote(e.getKey())).append(':');
                write(e.getValue(), out);
            }
            out.append('}');
        } else if (node.isArray()) {
            out.append('[');
            boolean first = true;
            for (JsonNode element : node) {
                if (!first) {
                    out.append(',');
                }
                first = false;
                write(element, out);
            }
            out.append(']');
        } else {
            out.append(
                    node.toString()); // a JSON scalar: quoted and escaped string, number, boolean
        }
    }

    private static String quote(String s) {
        return StringNode.valueOf(s).toString();
    }

    private static String sha256(String s) {
        try {
            byte[] digest =
                    MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is required by every Java platform", e);
        }
    }
}
