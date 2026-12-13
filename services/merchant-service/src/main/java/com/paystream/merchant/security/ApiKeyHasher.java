package com.paystream.merchant.security;

import java.nio.charset.StandardCharsets;
import java.security.InvalidKeyException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Map;
import java.util.TreeMap;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * Hashes API key secrets as {@code HMAC-SHA256(pepper, secret)}.
 *
 * <ul>
 *   <li><b>Why not BCrypt/Argon2 (like passwords)?</b> Slow hashes protect <i>low-entropy</i>
 *       secrets from guessing. A 256-bit random secret can't be guessed, so slowness buys nothing
 *       and would cost ~50 ms on every API call. A salted hash would also make lookup by hash
 *       impossible; we look up by prefix instead, but the point stands for any design.
 *   <li><b>Why HMAC with a pepper instead of plain SHA-256?</b> The pepper is a server-side secret
 *       kept outside the database. A leaked database dump alone can't even confirm a guessed key.
 *   <li><b>Why a version?</b> Each row records which pepper hashed it, so peppers can be rotated
 *       without reissuing every key.
 * </ul>
 */
public class ApiKeyHasher {

    private final Map<Integer, byte[]> peppers;
    private final int currentVersion;

    public ApiKeyHasher(Map<Integer, String> base64Peppers, int currentVersion) {
        if (!base64Peppers.containsKey(currentVersion)) {
            throw new IllegalStateException(
                    "No API key pepper configured for current version " + currentVersion);
        }
        this.peppers = new TreeMap<>();
        base64Peppers.forEach((version, value) -> {
            byte[] bytes = Base64.getDecoder().decode(value);
            if (bytes.length < 32) {
                throw new IllegalStateException(
                        "API key pepper v" + version + " must be at least 32 bytes");
            }
            peppers.put(version, bytes);
        });
        this.currentVersion = currentVersion;
    }

    public int currentVersion() {
        return currentVersion;
    }

    /** Lower-case hex, 64 chars. */
    public String hash(String secret, int pepperVersion) {
        byte[] pepper = peppers.get(pepperVersion);
        if (pepper == null) {
            throw new IllegalStateException("Unknown pepper version " + pepperVersion);
        }
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(pepper, "HmacSHA256"));
            return HexFormat.of()
                    .formatHex(mac.doFinal(secret.getBytes(StandardCharsets.US_ASCII)));
        } catch (NoSuchAlgorithmException | InvalidKeyException e) {
            throw new IllegalStateException("HMAC-SHA256 unavailable", e);
        }
    }

    /**
     * Constant-time comparison: {@code String.equals} returns at the first differing character, and
     * that timing difference can, in principle, leak how much of a guess was right.
     */
    public boolean matches(String secret, String expectedHash, int pepperVersion) {
        byte[] actual = hash(secret, pepperVersion).getBytes(StandardCharsets.US_ASCII);
        return MessageDigest.isEqual(actual, expectedHash.getBytes(StandardCharsets.US_ASCII));
    }
}
