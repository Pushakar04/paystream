package com.paystream.merchant.domain;

import java.util.EnumSet;
import java.util.Set;

/**
 * Dashboard roles and what each may do: the authorization matrix of the Phase 2 design (§6.5), as
 * code. API-key callers have no role; see {@link Permission}.
 */
public enum Role {
    OWNER(
            EnumSet.of(
                    Permission.VIEW_MERCHANT,
                    Permission.MANAGE_USERS,
                    Permission.VIEW_API_KEYS,
                    Permission.MANAGE_TEST_KEYS,
                    Permission.MANAGE_LIVE_KEYS,
                    Permission.VIEW_AUDIT_LOG)),
    ADMIN(
            EnumSet.of(
                    Permission.VIEW_MERCHANT,
                    Permission.MANAGE_USERS,
                    Permission.VIEW_API_KEYS,
                    Permission.MANAGE_TEST_KEYS,
                    Permission.MANAGE_LIVE_KEYS,
                    Permission.VIEW_AUDIT_LOG)),
    DEVELOPER(
            EnumSet.of(
                    Permission.VIEW_MERCHANT,
                    Permission.VIEW_API_KEYS,
                    Permission.MANAGE_TEST_KEYS)),
    VIEWER(EnumSet.of(Permission.VIEW_MERCHANT, Permission.VIEW_API_KEYS));

    private final Set<Permission> permissions;

    Role(Set<Permission> permissions) {
        this.permissions = permissions;
    }

    public boolean can(Permission permission) {
        return permissions.contains(permission);
    }

    /** ADMINs manage users, but can never create, change or promote to OWNER. */
    public boolean canAssign(Role target) {
        return this == OWNER || (this == ADMIN && target != OWNER);
    }
}
