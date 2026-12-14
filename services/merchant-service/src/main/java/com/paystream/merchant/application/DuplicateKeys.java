package com.paystream.merchant.application;

import org.springframework.dao.DataIntegrityViolationException;

/** Recognizes which unique constraint a failed INSERT hit. */
final class DuplicateKeys {

    private DuplicateKeys() {}

    static boolean isDuplicateEmail(DataIntegrityViolationException e) {
        Throwable cause = e.getMostSpecificCause();
        String message = cause.getMessage();
        return message != null && message.contains("uk_merchant_users_email");
    }
}
