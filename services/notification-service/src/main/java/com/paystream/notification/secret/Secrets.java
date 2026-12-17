package com.paystream.notification.secret;

import java.security.SecureRandom;
import java.util.Base64;

/** Signing secrets: {@code whsec_} + 32 random bytes, base64url without padding (design §2.10). */
public final class Secrets {

    public static final String PREFIX = "whsec_";
    private static final SecureRandom RANDOM = new SecureRandom();

    private Secrets() {}

    public static String generate() {
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        return PREFIX + Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }
}
