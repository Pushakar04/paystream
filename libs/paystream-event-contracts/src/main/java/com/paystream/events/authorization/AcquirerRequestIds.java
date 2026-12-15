package com.paystream.events.authorization;

import com.paystream.common.id.IdPrefix;
import com.paystream.events.Fields;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * {@code acquirer_request_id} = {@code <payment_id>:<operation>:<attempt>}, e.g. {@code
 * pay_01JF...:authorize:1} (decision P7-2).
 *
 * <p>It names one money operation at the acquirer and is the acquirer's idempotency key. A resend
 * of the command and every status inquiry about it use the same value, so the acquirer can never do
 * the operation twice. It is not the command id: that is the command's {@code event_id}, new on
 * every send, and the reply echoes it as {@code causation_id} (§2.3).
 */
public final class AcquirerRequestIds {

    private static final Pattern SHAPE = Pattern.compile("^([^:]+):([a-z]+):([1-9][0-9]{0,8})$");

    private AcquirerRequestIds() {}

    public static String of(String paymentId, AcquirerOperation operation, int attempt) {
        if (operation == AcquirerOperation.UNKNOWN || attempt < 1) {
            throw new IllegalArgumentException("operation must be known and attempt >= 1");
        }
        return check(
                paymentId,
                paymentId + ":" + operation.wireName() + ":" + attempt,
                operation,
                "acquirer_request_id");
    }

    /**
     * Checks that {@code value} belongs to {@code paymentId} and to {@code operation}. When reading
     * a newer message, {@code operation} may be {@code UNKNOWN} (an operation this build doesn't
     * know, such as a Phase 9 refund): then any operation word is accepted.
     */
    public static String check(
            String paymentId, String value, AcquirerOperation operation, String field) {
        Fields.required(value, field);
        Fields.required(operation, "operation");
        Matcher m = SHAPE.matcher(value);
        if (!m.matches()) {
            throw new IllegalArgumentException(
                    field + " must be <payment_id>:<operation>:<attempt>");
        }
        Fields.publicId(IdPrefix.PAYMENT, m.group(1), field + " payment part");
        if (!m.group(1).equals(paymentId)) {
            throw new IllegalArgumentException(field + " belongs to another payment");
        }
        if (operation != AcquirerOperation.UNKNOWN && !m.group(2).equals(operation.wireName())) {
            throw new IllegalArgumentException(
                    field + " must be for operation '" + operation.wireName() + "'");
        }
        return value;
    }
}
