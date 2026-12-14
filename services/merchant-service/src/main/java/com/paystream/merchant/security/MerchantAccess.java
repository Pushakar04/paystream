package com.paystream.merchant.security;

import com.paystream.common.error.ErrorCode;
import com.paystream.common.error.PaystreamException;
import com.paystream.merchant.domain.Permission;
import com.paystream.merchant.domain.Role;
import com.paystream.security.Caller;

/**
 * merchant-service's authorization rules for a {@link Caller}: what each caller type and dashboard
 * role may do here (Phase 2 design §6.5). The shared {@link Caller} only carries verified facts;
 * the meaning of a role belongs to this service.
 */
public final class MerchantAccess {

    private MerchantAccess() {}

    /** The caller's dashboard role, or null for non-user callers. */
    public static Role role(Caller caller) {
        // The passport converter only admits PassportClaims.KNOWN_ROLES, which RoleTest keeps
        // identical to Role's constants, so valueOf can't fail for a verified passport.
        return caller.isUser() ? Role.valueOf(caller.role()) : null;
    }

    public static boolean can(Caller caller, Permission permission) {
        return switch (caller.type()) {
            case USER -> role(caller).can(permission);
            case API_KEY -> permission == Permission.VIEW_MERCHANT; // keys can't manage anything
            case SERVICE, ANONYMOUS -> false;
        };
    }

    public static void require(Caller caller, Permission permission) {
        if (!can(caller, permission)) {
            throw new PaystreamException(
                    ErrorCode.INSUFFICIENT_ROLE,
                    "This action requires the " + permission + " permission.");
        }
    }
}
