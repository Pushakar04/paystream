package com.paystream.notification.endpoint;

import com.paystream.common.apikey.ApiKeyMode;
import com.paystream.common.error.ErrorCode;
import com.paystream.common.error.PaystreamException;
import com.paystream.security.Caller;
import java.util.Set;

/**
 * Who may do what with webhooks (design §2.11), shared by the endpoint API and the delivery log.
 *
 * <ul>
 *   <li>Reads: an API key (its own mode only) or a dashboard user of any role (both modes).
 *   <li>Writes (manage endpoints, redeliver): API keys, and users with OWNER, ADMIN or DEVELOPER.
 * </ul>
 */
public final class Access {

    static final Set<String> WRITE_ROLES = Set.of("OWNER", "ADMIN", "DEVELOPER");

    private Access() {}

    public static void requireRead(Caller caller) {
        if (!caller.isApiKey() && !caller.isUser()) {
            throw new PaystreamException(ErrorCode.FORBIDDEN, "An API key or a user is required.");
        }
    }

    /**
     * @param what for the message, e.g. "Managing webhook endpoints"
     */
    public static void requireWrite(Caller caller, String what) {
        requireRead(caller);
        if (caller.isUser() && !WRITE_ROLES.contains(caller.role())) {
            throw new PaystreamException(
                    ErrorCode.INSUFFICIENT_ROLE,
                    what + " needs the OWNER, ADMIN or DEVELOPER role.");
        }
    }

    /** False for an API key of the other mode: the row is then "not found" for it. */
    public static boolean sees(Caller caller, boolean livemode) {
        return !caller.isApiKey() || livemode == (caller.mode() == ApiKeyMode.LIVE);
    }
}
