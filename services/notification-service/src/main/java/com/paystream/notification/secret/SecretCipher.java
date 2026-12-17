package com.paystream.notification.secret;

import java.nio.ByteBuffer;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.Objects;
import javax.crypto.Cipher;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * Encrypts endpoint signing secrets at rest with AES-256-GCM (design §2.10, P10-10).
 *
 * <p>Encrypted, not hashed: every delivery has to sign with the plaintext. GCM is authenticated: a
 * changed byte fails to decrypt instead of producing a wrong secret. The {@code context} (the
 * endpoint id) is bound as additional authenticated data, so a ciphertext copied onto another
 * endpoint's row doesn't decrypt there. Output: 12-byte random nonce ‖ ciphertext ‖ 16-byte tag.
 *
 * <p>One active key ({@code keyId}); the id is stored next to each ciphertext so the key can be
 * rotated later (Phase 15/17: AWS KMS behind this class).
 */
public final class SecretCipher {

    private static final int NONCE_BYTES = 12;
    private static final int TAG_BITS = 128;
    private static final SecureRandom RANDOM = new SecureRandom();

    private final SecretKey key;
    private final String keyId;

    /**
     * @param base64Key 32 bytes, base64
     * @throws IllegalArgumentException a missing or wrong-size key: startup fails
     */
    public SecretCipher(String base64Key, String keyId) {
        if (base64Key == null || base64Key.isBlank()) {
            throw new IllegalArgumentException("paystream.webhooks.secrets.key is not set");
        }
        byte[] raw = Base64.getDecoder().decode(base64Key.strip());
        if (raw.length != 32) {
            throw new IllegalArgumentException(
                    "paystream.webhooks.secrets.key must be 32 bytes (AES-256), got " + raw.length);
        }
        if (keyId == null || keyId.isBlank() || keyId.length() > 16) {
            throw new IllegalArgumentException("paystream.webhooks.secrets.key-id: 1-16 chars");
        }
        this.key = new SecretKeySpec(raw, "AES");
        this.keyId = keyId;
    }

    public String keyId() {
        return keyId;
    }

    public byte[] encrypt(String plaintext, byte[] context) {
        Objects.requireNonNull(plaintext, "plaintext");
        byte[] nonce = new byte[NONCE_BYTES];
        RANDOM.nextBytes(nonce);
        try {
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, nonce));
            c.updateAAD(context);
            byte[] ct = c.doFinal(plaintext.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            return ByteBuffer.allocate(nonce.length + ct.length).put(nonce).put(ct).array();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("AES-GCM unavailable", e);
        }
    }

    /**
     * @throws SecretUnreadableException another key, another endpoint's ciphertext, or tampering
     */
    public String decrypt(byte[] stored, String storedKeyId, byte[] context) {
        if (!keyId.equals(storedKeyId)) {
            throw new SecretUnreadableException(
                    "encrypted with key " + storedKeyId + ", not loaded");
        }
        if (stored == null || stored.length <= NONCE_BYTES) {
            throw new SecretUnreadableException("ciphertext too short");
        }
        try {
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(
                    Cipher.DECRYPT_MODE,
                    key,
                    new GCMParameterSpec(TAG_BITS, stored, 0, NONCE_BYTES));
            c.updateAAD(context);
            byte[] pt = c.doFinal(stored, NONCE_BYTES, stored.length - NONCE_BYTES);
            return new String(pt, java.nio.charset.StandardCharsets.UTF_8);
        } catch (javax.crypto.AEADBadTagException e) {
            throw new SecretUnreadableException("authentication failed (wrong key or context)");
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("AES-GCM unavailable", e);
        }
    }

    /** The stored secret can't be decrypted: never guessed around, the caller fails loudly. */
    public static final class SecretUnreadableException extends RuntimeException {
        public SecretUnreadableException(String message) {
            super(message);
        }
    }
}
