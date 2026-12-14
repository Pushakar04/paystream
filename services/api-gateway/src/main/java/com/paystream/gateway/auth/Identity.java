package com.paystream.gateway.auth;

import java.util.List;

/**
 * Who is calling, as established by the gateway. Becomes the passport's claims.
 *
 * @param subject {@code usr_...} or {@code key_...}; "anonymous" for public routes
 * @param merchantId {@code mer_...}; null for anonymous callers
 * @param roles the user's role (one element) for USER; empty otherwise
 * @param mode {@code test|live} for API_KEY; null otherwise
 */
public record Identity(
        Type type,
        String subject,
        String merchantId,
        List<String> roles,
        String mode,
        String clientIp) {

    public enum Type {
        ANONYMOUS,
        USER,
        API_KEY
    }

    public static Identity anonymous(String clientIp) {
        return new Identity(Type.ANONYMOUS, "anonymous", null, List.of(), null, clientIp);
    }

    /**
     * Whose bucket a request is counted against: the IP for anonymous traffic, the user for
     * dashboard sessions, and the merchant for API keys (so a merchant can't multiply its limit by
     * creating ten keys).
     */
    public String rateLimitKey() {
        return switch (type) {
            case ANONYMOUS -> "ip:" + clientIp;
            case USER -> "usr:" + subject;
            case API_KEY -> "mer:" + merchantId;
        };
    }
}
