package com.paystream.reporting.query;

import com.paystream.common.apikey.ApiKeyMode;
import com.paystream.common.error.ErrorCode;
import com.paystream.common.error.PaystreamException;
import com.paystream.security.Caller;

/**
 * Who may read reports, and in which mode (phase-12 §5.1). The same rules as reading one payment on
 * payment-service, so the list never shows what the item endpoint would refuse:
 *
 * <ul>
 *   <li>An API key or a dashboard user; anything else (anonymous, service) gets 403.
 *   <li>The merchant is always the caller's, never a parameter.
 *   <li>An API key reads its own mode only: {@code livemode} may repeat it; a different value is
 *       403 {@code mode_mismatch}, so a test key can never page through live payments.
 *   <li>A user picks the mode with {@code livemode}; without it, test mode (never live by
 *       accident).
 * </ul>
 */
final class ReadAccess {

    private ReadAccess() {}

    /** The mode to read, after checking the caller may read at all. */
    static boolean livemode(Caller caller, Boolean requested) {
        if (caller.isApiKey()) {
            boolean keyLive = caller.mode() == ApiKeyMode.LIVE;
            if (requested != null && requested != keyLive) {
                throw new PaystreamException(
                        ErrorCode.MODE_MISMATCH,
                        "A " + caller.mode().lower() + " key works with livemode=" + keyLive + ".");
            }
            return keyLive;
        }
        if (caller.isUser()) {
            return requested != null && requested;
        }
        throw new PaystreamException(ErrorCode.FORBIDDEN, "An API key or a user is required.");
    }
}
