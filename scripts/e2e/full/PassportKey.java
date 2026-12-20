import java.math.BigInteger;
import java.security.KeyPairGenerator;
import java.security.interfaces.ECPrivateKey;
import java.security.interfaces.ECPublicKey;
import java.security.spec.ECGenParameterSpec;
import java.util.Base64;
import java.util.UUID;

/**
 * Prints a fresh private EC P-256 JWK for the gateway's passport signing (PASSPORT_SIGNING_JWK).
 *
 * <p>The full-stack suite runs two gateways (F2). In a real deployment every gateway instance signs
 * passports with the same configured key, which services verify through the JWKS. In the local
 * profile each gateway would otherwise make its own ephemeral key, and services fetch the JWKS from
 * gateway A only. LOCAL-ONLY: generated per run, kept under var/ (git-ignored), never committed.
 *
 * <p>{@code java scripts/e2e/full/PassportKey.java}
 */
public class PassportKey {
    public static void main(String[] args) throws Exception {
        KeyPairGenerator gen = KeyPairGenerator.getInstance("EC");
        gen.initialize(new ECGenParameterSpec("secp256r1"));
        var pair = gen.generateKeyPair();
        var pub = (ECPublicKey) pair.getPublic();
        var priv = (ECPrivateKey) pair.getPrivate();
        System.out.printf(
                "{\"kty\":\"EC\",\"crv\":\"P-256\",\"use\":\"sig\",\"kid\":\"e2e-%s\",\"x\":\"%s\",\"y\":\"%s\",\"d\":\"%s\"}%n",
                UUID.randomUUID(),
                b64(pub.getW().getAffineX()),
                b64(pub.getW().getAffineY()),
                b64(priv.getS()));
    }

    /** A coordinate as exactly 32 big-endian bytes (RFC 7518 §6.2.1), base64url without padding. */
    private static String b64(BigInteger n) {
        byte[] raw = n.toByteArray();
        byte[] fixed = new byte[32];
        int copy = Math.min(raw.length, 32);
        System.arraycopy(raw, raw.length - copy, fixed, 32 - copy, copy);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(fixed);
    }
}
