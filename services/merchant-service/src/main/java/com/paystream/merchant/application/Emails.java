package com.paystream.merchant.application;

import java.util.Locale;

/** Emails are compared and stored trimmed and lower-cased (Phase 1 lesson 4: be explicit). */
final class Emails {

    private Emails() {}

    static String normalize(String email) {
        return email.strip().toLowerCase(Locale.ROOT);
    }
}
