package com.paystream.authorization.application;

/** {@code authorization_attempts.status}. */
public enum AttemptStatus {
    /** Written in TX1, before the POST. Still PENDING later = we crashed mid-call (§4.2). */
    PENDING,
    SUCCEEDED,
    DECLINED,
    FAILED,
    /** Maybe processed: resolved by inquiry only, never by a second POST. */
    UNKNOWN;

    /** A final status is never changed again, whatever a later inquiry says. */
    public boolean isFinal() {
        return this == SUCCEEDED || this == DECLINED || this == FAILED;
    }
}
