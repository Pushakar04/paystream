package com.paystream.security;

import com.paystream.common.apikey.ApiKeyMode;
import com.paystream.common.error.ErrorCode;
import com.paystream.common.error.PaystreamException;
import java.util.UUID;

/**
 * Who is calling, as stated by the gateway-signed passport. Inject it with
 * {@code @AuthenticationPrincipal Caller caller}.
 *
 * <p>What a caller may <i>do</i> is each service's own business: merchant-service maps {@link
 * #role()} to its permissions, payment-service decides per endpoint. This record only carries the
 * verified facts.
 *
 * @param subjectId user id (USER) or API key id (API_KEY); null otherwise
 * @param merchantId the tenant; null for SERVICE and ANONYMOUS
 * @param role one of {@link PassportClaims#ROLES} for USER; null otherwise
 * @param mode test/live for API_KEY; null otherwise
 * @param clientIp the client address the gateway saw ({@code cip} claim); may be null
 */
public record Caller(
        Type type, UUID subjectId, UUID merchantId, String role, ApiKeyMode mode, String clientIp) {

    public enum Type {
        USER,
        API_KEY,
        SERVICE,
        /** Passport for a public endpoint (register, login): carries only the client IP. */
        ANONYMOUS
    }

    public boolean isUser() {
        return type == Type.USER;
    }

    public boolean isApiKey() {
        return type == Type.API_KEY;
    }

    /** For dashboard-only endpoints (e.g. managing keys or users is never allowed for API keys). */
    public void requireUser() {
        if (type != Type.USER) {
            throw new PaystreamException(
                    ErrorCode.FORBIDDEN, "This endpoint requires a dashboard user.");
        }
    }

    /** For server-to-server endpoints (e.g. creating a payment needs an API key). */
    public void requireApiKey() {
        if (type != Type.API_KEY) {
            throw new PaystreamException(ErrorCode.FORBIDDEN, "This endpoint requires an API key.");
        }
    }
}
