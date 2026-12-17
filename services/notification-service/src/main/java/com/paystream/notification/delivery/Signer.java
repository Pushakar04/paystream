package com.paystream.notification.delivery;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.HexFormat;
import java.util.List;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * The {@code Paystream-Signature} header (design §2.10, blueprint §15):
 *
 * <pre>
 * Paystream-Signature: t=1734084931,v1=5257a8…,v1=…
 * v1 = hex(HMAC-SHA256(key = the secret's UTF-8 bytes, message = t + "." + raw body))
 * </pre>
 *
 * One {@code v1} per signing secret: during a rotation overlap both the new and the previous secret
 * sign, so a merchant that has deployed either one verifies. The timestamp is signed too, so a
 * captured request can't be replayed later with a new {@code t}.
 */
public final class Signer {

    public static final String HEADER = "Paystream-Signature";

    private Signer() {}

    /**
     * @param secrets the current secret first, then the previous one if it is still valid
     */
    public static String header(long timestampSeconds, byte[] body, List<String> secrets) {
        if (secrets.isEmpty()) {
            throw new IllegalArgumentException("at least one secret");
        }
        StringBuilder out = new StringBuilder("t=").append(timestampSeconds);
        for (String secret : secrets) {
            out.append(",v1=").append(v1(timestampSeconds, body, secret));
        }
        return out.toString();
    }

    public static String v1(long timestampSeconds, byte[] body, String secret) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            mac.update((timestampSeconds + ".").getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(mac.doFinal(body));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("HmacSHA256 unavailable", e);
        }
    }
}
