package com.paystream.merchant.security;

import com.paystream.common.apikey.ApiKeyMode;
import com.paystream.common.error.ErrorCode;
import com.paystream.common.error.PaystreamException;
import com.paystream.merchant.domain.Permission;
import com.paystream.merchant.domain.Role;
import java.util.UUID;

/**
 * Who is calling, as stated by the gateway passport. Controllers pass it to application services,
 * which make every authorization decision: the services enforce the matrix themselves rather than
 * trusting that the gateway did (defence in depth).
 *
 * @param subjectId the user or API key id; null for SERVICE callers
 * @param merchantId the tenant; null for SERVICE callers
 * @param role the user's role; null unless {@code type == USER}
 * @param mode API key mode; null unless {@code type == API_KEY}
 * @param clientIp the end client's IP as seen by the gateway (passport claim {@code cip}); null for
 *     SERVICE callers
 */
public record Caller(
        Type type, UUID subjectId, UUID merchantId, Role role, ApiKeyMode mode, String clientIp) {

    public enum Type {
        USER,
        API_KEY,
        SERVICE,
        /** Passport for a public endpoint (register, login): carries only the client IP. */
        ANONYMOUS
    }

    public boolean can(Permission permission) {
        return switch (type) {
            case USER -> role.can(permission);
            case API_KEY -> permission == Permission.VIEW_MERCHANT; // keys can't manage anything
            case SERVICE, ANONYMOUS -> false;
        };
    }

    public void require(Permission permission) {
        if (!can(permission)) {
            throw new PaystreamException(
                    ErrorCode.INSUFFICIENT_ROLE,
                    "This action requires the " + permission + " permission.");
        }
    }

    /** For user-only endpoints (managing keys/users is never allowed for API keys). */
    public void requireUser() {
        if (type != Type.USER) {
            throw new PaystreamException(
                    ErrorCode.FORBIDDEN, "This endpoint requires a dashboard user.");
        }
    }
}
