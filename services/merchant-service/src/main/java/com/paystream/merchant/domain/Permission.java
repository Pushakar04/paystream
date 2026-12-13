package com.paystream.merchant.domain;

/** Actions guarded by the authorization matrix. Granted to roles in {@link Role}. */
public enum Permission {
    VIEW_MERCHANT,
    MANAGE_USERS,
    VIEW_API_KEYS,
    MANAGE_TEST_KEYS,
    MANAGE_LIVE_KEYS,
    VIEW_AUDIT_LOG;

    public static Permission manageKeys(ApiKey.Mode mode) {
        return mode == ApiKey.Mode.LIVE ? MANAGE_LIVE_KEYS : MANAGE_TEST_KEYS;
    }
}
