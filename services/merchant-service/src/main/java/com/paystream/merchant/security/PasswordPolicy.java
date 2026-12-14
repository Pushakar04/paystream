package com.paystream.merchant.security;

import com.paystream.common.error.ErrorCode;
import com.paystream.common.error.PaystreamException;

/**
 * NIST SP 800-63B style: length over composition rules. No "must contain a digit and a symbol":
 * such rules produce {@code Password1!}, not strong passwords. Long passphrases are encouraged.
 *
 * <p>Length is counted in Unicode code points, so a password in Hindi or with emoji is measured the
 * way the user sees it. The upper bound stops someone from making us hash a 10 MB "password".
 */
public final class PasswordPolicy {

    public static final int MIN_LENGTH = 12;
    public static final int MAX_LENGTH = 128;

    private PasswordPolicy() {}

    public static void check(String password) {
        int length = password == null ? 0 : password.codePointCount(0, password.length());
        if (length < MIN_LENGTH || length > MAX_LENGTH) {
            throw new PaystreamException(
                    ErrorCode.VALIDATION_FAILED,
                    "password must be between "
                            + MIN_LENGTH
                            + " and "
                            + MAX_LENGTH
                            + " characters.");
        }
    }
}
