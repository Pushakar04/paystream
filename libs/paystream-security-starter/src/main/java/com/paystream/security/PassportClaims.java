package com.paystream.security;

import java.util.Set;

/**
 * The passport's claim vocabulary: a contract between the gateway (which mints passports) and every
 * service (which reads them). Renaming anything here is a breaking change.
 */
public final class PassportClaims {

    public static final String TYPE = "typ";
    public static final String MERCHANT = "mer";
    public static final String ROLES = "roles";
    public static final String MODE = "mode";
    public static final String CLIENT_IP = "cip";

    /**
     * Dashboard role names a passport may carry. merchant-service owns what each role may do (its
     * {@code Role} enum); a test there keeps the two lists identical. A passport with any other
     * role is rejected (401), like any other passport we can't fully understand.
     */
    public static final Set<String> KNOWN_ROLES = Set.of("OWNER", "ADMIN", "DEVELOPER", "VIEWER");

    private PassportClaims() {}
}
