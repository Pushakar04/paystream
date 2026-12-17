package com.paystream.notification.endpoint;

import com.paystream.common.error.ErrorCode;
import com.paystream.common.error.PaystreamException;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * The public event types a merchant can subscribe to (design §2.3, P10-3), plus {@code "*"}.
 *
 * <p>The internal events are not a public contract: only these ten names exist for merchants.
 * Adding one is a contract change (new schema in the contracts library, 10b).
 */
public final class EventTypes {

    public static final String ALL = "*";

    public static final Set<String> PUBLIC =
            Set.of(
                    "payment.authorized",
                    "payment.captured",
                    "payment.declined",
                    "payment.failed",
                    "payment.cancelled",
                    "payment.expired",
                    "payment.outcome_unknown",
                    "payment.capture_failed",
                    "refund.succeeded",
                    "refund.failed");

    private EventTypes() {}

    /**
     * Validates a subscription list and removes duplicates, keeping the order given.
     *
     * @throws PaystreamException 400 for an empty list, 422 {@code unknown_event_type} for a name
     *     that isn't public, 400 when {@code "*"} is mixed with names (it already means all)
     */
    public static List<String> normalize(List<String> requested) {
        if (requested == null || requested.isEmpty()) {
            throw new PaystreamException(
                    ErrorCode.VALIDATION_FAILED, "enabled_events must list at least one type.");
        }
        Set<String> out = new LinkedHashSet<>();
        for (String type : requested) {
            if (type == null || !(PUBLIC.contains(type) || ALL.equals(type))) {
                throw new PaystreamException(
                        ErrorCode.UNKNOWN_EVENT_TYPE, "Unknown event type: " + type);
            }
            out.add(type);
        }
        if (out.contains(ALL) && out.size() > 1) {
            throw new PaystreamException(
                    ErrorCode.VALIDATION_FAILED,
                    "\"*\" subscribes to every type; don't combine it with other types.");
        }
        return List.copyOf(out);
    }

    /** Does a subscription receive this type? (Used by the fan-out in 10b.) */
    public static boolean matches(List<String> enabled, String type) {
        return enabled.contains(ALL) || enabled.contains(type);
    }
}
