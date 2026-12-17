package com.paystream.authorization.acquirer;

import com.paystream.authorization.acquirer.AcquirerOutcome.Approved;
import com.paystream.authorization.acquirer.AcquirerOutcome.Captured;
import com.paystream.authorization.acquirer.AcquirerOutcome.Declined;
import com.paystream.authorization.acquirer.AcquirerOutcome.Failed;
import com.paystream.authorization.acquirer.AcquirerOutcome.NotFound;
import com.paystream.authorization.acquirer.AcquirerOutcome.Refunded;
import com.paystream.authorization.acquirer.AcquirerOutcome.Unknown;
import com.paystream.authorization.acquirer.AcquirerOutcome.Voided;
import com.paystream.events.Fields;
import com.paystream.events.authorization.AcquirerOperation;
import com.paystream.events.authorization.OperationFailureCode;
import com.paystream.events.authorization.UnknownOutcomeReason;
import com.paystream.events.payment.CardBrand;
import java.net.ConnectException;
import java.net.UnknownHostException;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpTimeoutException;
import java.nio.channels.UnresolvedAddressException;
import java.util.Locale;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The most important table of Phase 7 (design §2.5), as code. Pure functions, no I/O.
 *
 * <table>
 *   <tr><th>On the wire</th><th>Processed?</th><th>Outcome</th></tr>
 *   <tr><td>200 with a result</td><td>yes</td><td>Approved / Captured / Voided / Refunded /
 *       Declined</td></tr>
 *   <tr><td>4xx on a POST</td><td>no (refused)</td><td>FAILED acquirer_rejected_request</td></tr>
 *   <tr><td>connect refused / connect timeout / unknown host</td><td>no (never sent)</td>
 *       <td>FAILED acquirer_unreachable</td></tr>
 *   <tr><td>read timeout, reset, 5xx, unreadable 2xx</td><td><b>maybe</b></td><td>UNKNOWN</td></tr>
 * </table>
 *
 * <p>When in doubt, UNKNOWN. Calling something FAILED that the bank actually did would let the
 * payment be retried and charge the payer twice; calling it UNKNOWN only costs an inquiry.
 *
 * <p>An <b>inquiry</b> ({@code GET /status}) never changes anything at the bank, so its failures
 * say nothing about the original request: they are all UNKNOWN, never FAILED.
 */
public final class OutcomeClassifier {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private OutcomeClassifier() {}

    public static AcquirerOutcome fromResponse(
            AcquirerOperation operation,
            String requestId,
            int status,
            String body,
            boolean inquiry) {
        if (status == 200) {
            return fromBody(operation, requestId, body);
        }
        if (inquiry && status == 404 && says(body, "status", "NOT_FOUND")) {
            return new NotFound();
        }
        if (status >= 500) {
            return new Unknown(UnknownOutcomeReason.ACQUIRER_5XX);
        }
        if (status >= 400 && status < 500 && !inquiry) {
            // The acquirer refused the request itself (validation, auth, conflict): it did nothing.
            return new Failed(OperationFailureCode.ACQUIRER_REJECTED_REQUEST);
        }
        return new Unknown(UnknownOutcomeReason.INVALID_RESPONSE);
    }

    public static AcquirerOutcome fromException(Throwable error, boolean inquiry) {
        if (neverSent(error)) {
            return inquiry
                    ? new Unknown(UnknownOutcomeReason.ACQUIRER_UNREACHABLE)
                    : new Failed(OperationFailureCode.ACQUIRER_UNREACHABLE);
        }
        if (error instanceof HttpTimeoutException) {
            return new Unknown(UnknownOutcomeReason.TIMEOUT); // sent, no answer in time
        }
        return new Unknown(UnknownOutcomeReason.CONNECTION_RESET); // any other I/O: maybe sent
    }

    /**
     * True only when the connection was never established, so no byte of the request left. Checked
     * before {@link HttpTimeoutException}, of which {@link HttpConnectTimeoutException} is a
     * subclass.
     */
    static boolean neverSent(Throwable error) {
        for (Throwable t = error; t != null; t = t.getCause()) {
            if (t instanceof HttpConnectTimeoutException
                    || t instanceof ConnectException
                    || t instanceof UnknownHostException
                    || t instanceof UnresolvedAddressException) {
                return true;
            }
            if (t.getCause() == t) {
                break;
            }
        }
        return false;
    }

    private static AcquirerOutcome fromBody(
            AcquirerOperation operation, String requestId, String body) {
        try {
            JsonNode n = JSON.readTree(body);
            if (!requestId.equals(n.path("request_id").asString(""))) {
                return new Unknown(UnknownOutcomeReason.INVALID_RESPONSE); // not our answer
            }
            String status = n.path("status").asString("");
            if (status.equals("DECLINED")) {
                return new Declined(
                        Fields.code(n.path("decline_code").asString(null), "decline_code"));
            }
            return switch (operation) {
                case AUTHORIZE ->
                        status.equals("APPROVED")
                                ? new Approved(
                                        Fields.positiveAmount(n.path("amount").asLong(0), "amount"),
                                        Fields.currency(
                                                n.path("currency").asString(null), "currency"),
                                        Fields.authorizationCode(
                                                n.path("authorization_code").asString(null),
                                                "authorization_code"),
                                        Fields.acquirerReference(
                                                n.path("acquirer_reference").asString(null),
                                                "acquirer_reference"),
                                        brand(n.path("card").path("brand").asString("")),
                                        Fields.last4(
                                                n.path("card").path("last4").asString(null),
                                                "card.last4"))
                                : invalid();
                case CAPTURE ->
                        status.equals("CAPTURED")
                                ? new Captured(
                                        Fields.positiveAmount(n.path("amount").asLong(0), "amount"),
                                        Fields.currency(
                                                n.path("currency").asString(null), "currency"),
                                        Fields.acquirerReference(
                                                n.path("acquirer_reference").asString(null),
                                                "acquirer_reference"))
                                : invalid();
                case VOID -> status.equals("VOIDED") ? new Voided() : invalid();
                case REFUND ->
                        status.equals("REFUNDED")
                                ? new Refunded(
                                        Fields.positiveAmount(n.path("amount").asLong(0), "amount"),
                                        Fields.currency(
                                                n.path("currency").asString(null), "currency"),
                                        Fields.acquirerReference(
                                                n.path("acquirer_reference").asString(null),
                                                "acquirer_reference"))
                                : invalid();
                case UNKNOWN -> invalid();
            };
        } catch (RuntimeException e) { // unparseable JSON or a field that fails validation
            return invalid();
        }
    }

    private static CardBrand brand(String value) {
        return switch (value.toLowerCase(Locale.ROOT)) {
            case "visa" -> CardBrand.VISA;
            case "mastercard" -> CardBrand.MASTERCARD;
            default -> throw new IllegalArgumentException("unknown card brand " + value);
        };
    }

    private static Unknown invalid() {
        return new Unknown(UnknownOutcomeReason.INVALID_RESPONSE);
    }

    private static boolean says(String body, String field, String value) {
        try {
            return value.equals(JSON.readTree(body).path(field).asString(""));
        } catch (RuntimeException e) {
            return false;
        }
    }
}
