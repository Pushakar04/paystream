package com.paystream.security.ops;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The operators allowed on the management endpoints (phase-13 §2.2, P13-2), and the check of a
 * presented token.
 *
 * <p>A token is {@code pso_<operator>_<43 base64url>}: 256 random bits, so SHA-256 at rest is
 * enough (a slow hash protects guessable passwords; nobody guesses 256 bits). The configuration is
 * {@code name:<sha256 hex>} pairs separated by commas; only the hashes are ever configured.
 */
public final class OperatorTokens {

    /** Operator names: lower case, digits and '-'; no '_' (it separates the token's parts). */
    static final Pattern NAME = Pattern.compile("[a-z][a-z0-9-]{1,31}");

    static final Pattern TOKEN =
            Pattern.compile("pso_(" + NAME.pattern() + ")_([A-Za-z0-9_-]{43})");

    private static final Pattern HASH = Pattern.compile("[0-9a-f]{64}");

    /** Compared against when the name is unknown, so both cases cost one SHA-256 and a compare. */
    private static final byte[] NO_MATCH = new byte[32];

    private final Map<String, byte[]> hashes;

    private OperatorTokens(Map<String, byte[]> hashes) {
        this.hashes = Map.copyOf(hashes);
    }

    /**
     * @param config {@code "alice:<64 hex>,bob:<64 hex>"}; blank means no operator at all
     * @throws IllegalArgumentException on a malformed entry or a repeated name (startup fails)
     */
    public static OperatorTokens parse(String config) {
        Map<String, byte[]> hashes = new LinkedHashMap<>();
        if (config != null && !config.isBlank()) {
            for (String entry : config.split(",", -1)) {
                String e = entry.strip();
                int colon = e.indexOf(':');
                String name = colon < 0 ? e : e.substring(0, colon);
                String hash = colon < 0 ? "" : e.substring(colon + 1);
                if (!NAME.matcher(name).matches() || !HASH.matcher(hash).matches()) {
                    // Never echo the entry: a token pasted here by mistake must not reach a log.
                    throw new IllegalArgumentException(
                            "paystream.ops.operators: each entry must be <name>:<sha256 hex>, name"
                                    + " [a-z][a-z0-9-]{1,31}");
                }
                if (hashes.putIfAbsent(name, HexFormat.of().parseHex(hash)) != null) {
                    throw new IllegalArgumentException(
                            "paystream.ops.operators: operator '" + name + "' is listed twice");
                }
            }
        }
        return new OperatorTokens(hashes);
    }

    public boolean isEmpty() {
        return hashes.isEmpty();
    }

    public int size() {
        return hashes.size();
    }

    /** The operator a token belongs to, if it is well formed and its hash is configured. */
    public Optional<String> authenticate(String token) {
        if (token == null) {
            return Optional.empty();
        }
        Matcher m = TOKEN.matcher(token);
        if (!m.matches()) {
            return Optional.empty();
        }
        String name = m.group(1);
        byte[] expected = hashes.getOrDefault(name, NO_MATCH);
        boolean equal = MessageDigest.isEqual(sha256(token), expected);
        return equal && hashes.containsKey(name) ? Optional.of(name) : Optional.empty();
    }

    /**
     * The value to configure for a token: what {@code scripts/ops/new-operator-token.sh} prints.
     */
    public static String hashHex(String token) {
        return HexFormat.of().formatHex(sha256(token));
    }

    private static byte[] sha256(String s) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
