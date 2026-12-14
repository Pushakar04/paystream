package com.paystream.merchant.domain;

import com.paystream.common.apikey.ApiKeyMode;

/** Actions guarded by the authorization matrix. Granted to roles in {@link Role}. */
public enum Permission {
    VIEW_MERCHANT,
    MANAGE_USERS,
    VIEW_API_KEYS,
    MANAGE_TEST_KEYS,
    MANAGE_LIVE_KEYS,
    VIEW_AUDIT_LOG;

    public static Permission manageKeys(ApiKeyMode mode) {
        return mode == ApiKeyMode.LIVE ? MANAGE_LIVE_KEYS : MANAGE_TEST_KEYS;
    }
}
