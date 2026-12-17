package com.paystream.simulator.acquirer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.paystream.simulator.acquirer.Api.AuthorizeRequest;
import com.paystream.simulator.acquirer.Api.CaptureRequest;
import com.paystream.simulator.acquirer.Api.Status;
import com.paystream.simulator.acquirer.Api.VoidRequest;
import com.paystream.simulator.acquirer.Ledger.Reply;
import java.util.Random;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class LedgerTest {

    private final Ledger ledger = new Ledger(new Random(42));

    @Test
    void aRepeatedRequestGetsTheRecordedResultAndChangesNothing() {
        var first = ledger.authorize(auth("r1", "tok_visa"));
        var again = ledger.authorize(auth("r1", "tok_visa"));

        assertThat(again.result()).isEqualTo(first.result());
        assertThat(first.result().authorizationCode()).matches("[A-Z0-9]{6}");
        assertThat(ledger.calls("r1")).isEqualTo(2);
    }

    @Test
    void theSameRequestIdForADifferentRequestIsAConflict() {
        ledger.authorize(auth("r1", "tok_visa"));
        assertThatThrownBy(
                        () -> ledger.authorize(new AuthorizeRequest("r1", 999L, "INR", "tok_visa")))
                .isInstanceOf(Ledger.ConflictException.class);
    }

    @ParameterizedTest
    @CsvSource({
        "tok_visa,                       APPROVED, , NOW",
        "tok_mastercard,                 APPROVED, , NOW",
        "tok_decline_insufficient_funds, DECLINED, insufficient_funds, NOW",
        "tok_decline_do_not_honor,       DECLINED, do_not_honor, NOW",
        "tok_something_else,             DECLINED, invalid_token, NOW",
        "tok_timeout_then_success,       APPROVED, , SLOW",
        "tok_error_after_processing,     APPROVED, , ERROR_AFTER_PROCESSING",
    })
    void tokensDecideTheAuthorization(
            String token, Status status, String declineCode, Reply reply) {
        var d = ledger.authorize(auth("r-" + token, token));

        assertThat(d.result().status()).isEqualTo(status);
        assertThat(d.result().declineCode()).isEqualTo(declineCode);
        assertThat(d.reply()).isEqualTo(reply);
        // Whatever the reply, the inquiry sees what was recorded.
        assertThat(ledger.status("r-" + token)).contains(d.result());
    }

    @Test
    void notProcessedRecordsNothing() {
        var d = ledger.authorize(auth("r1", "tok_timeout_not_processed"));

        assertThat(d.reply()).isEqualTo(Reply.NOT_PROCESSED);
        assertThat(ledger.status("r1")).isEmpty();
        assertThat(ledger.calls("r1")).isEqualTo(1);
    }

    @Test
    void oneCaptureUpToTheAuthorizedAmount() {
        ledger.authorize(auth("a1", "tok_visa"));

        assertThat(ledger.capture(capture("c0", "a1", 1001)).result().declineCode())
                .isEqualTo("amount_exceeds_authorization");
        assertThat(ledger.capture(capture("c1", "a1", 600)).result().status())
                .isEqualTo(Status.CAPTURED);
        assertThat(ledger.capture(capture("c2", "a1", 100)).result().declineCode())
                .isEqualTo("already_captured");
        assertThat(ledger.voidAuthorization(new VoidRequest("v1", "a1")).result().declineCode())
                .isEqualTo("already_captured");
    }

    @Test
    void captureOfAnUnknownOrVoidedAuthorizationIsDeclined() {
        assertThat(ledger.capture(capture("c1", "nope", 10)).result().declineCode())
                .isEqualTo("authorization_not_found");
        ledger.authorize(auth("a1", "tok_visa"));
        ledger.voidAuthorization(new VoidRequest("v1", "a1"));
        assertThat(ledger.capture(capture("c2", "a1", 10)).result().declineCode())
                .isEqualTo("authorization_voided");
    }

    @Test
    void captureTokens() {
        ledger.authorize(auth("a1", "tok_capture_declined"));
        ledger.authorize(auth("a2", "tok_capture_timeout"));

        assertThat(ledger.capture(capture("c1", "a1", 10)).result().declineCode())
                .isEqualTo("authorization_expired");
        var slow = ledger.capture(capture("c2", "a2", 10));
        assertThat(slow.reply()).isEqualTo(Reply.SLOW);
        assertThat(slow.result().status())
                .isEqualTo(Status.CAPTURED); // done before the slow answer
    }

    @Test
    void voidIsUnavailableOnceForThatTokenThenSucceeds() {
        ledger.authorize(auth("a1", "tok_void_unavailable_once"));

        var first = ledger.voidAuthorization(new VoidRequest("v1", "a1"));
        var retry = ledger.voidAuthorization(new VoidRequest("v1", "a1"));

        assertThat(first.reply()).isEqualTo(Reply.UNAVAILABLE);
        assertThat(first.result()).isNull();
        assertThat(retry.result().status()).isEqualTo(Status.VOIDED);
        assertThat(ledger.calls("v1")).isEqualTo(2);
    }

    @Test
    void voidingTwiceWithAnotherRequestIdIsStillVoided() {
        ledger.authorize(auth("a1", "tok_visa"));
        ledger.voidAuthorization(new VoidRequest("v1", "a1"));

        assertThat(ledger.voidAuthorization(new VoidRequest("v2", "a1")).result().status())
                .isEqualTo(Status.VOIDED);
    }

    private static AuthorizeRequest auth(String id, String token) {
        return new AuthorizeRequest(id, 1000L, "INR", token);
    }

    private static CaptureRequest capture(String id, String authId, long amount) {
        return new CaptureRequest(id, authId, amount, "INR");
    }

    // --- Phase 9b: refunds ----------------------------------------------------------------------

    private static Api.RefundRequest refund(String id, String capture, long amount) {
        return new Api.RefundRequest(id, capture, amount, "INR");
    }

    private void captured(String auth, String capture, String token, long amount) {
        ledger.authorize(auth(auth, token));
        assertThat(ledger.capture(capture(capture, auth, amount)).result().status())
                .isEqualTo(Status.CAPTURED);
    }

    @Test
    void severalRefundsUpToTheCapturedAmount() {
        captured("a1", "c1", "tok_visa", 600);

        var first = ledger.refund(refund("r1", "c1", 400));
        assertThat(first.result().status()).isEqualTo(Status.REFUNDED);
        assertThat(first.result().operation()).isEqualTo(Api.Operation.REFUND);
        assertThat(first.result().amount()).isEqualTo(400);
        assertThat(first.result().acquirerReference()).startsWith("acq_");
        // the bank's own rule: 400 + 201 > 600, whatever the caller checked
        assertThat(ledger.refund(refund("r2", "c1", 201)).result().declineCode())
                .isEqualTo("refund_exceeds_captured");
        assertThat(ledger.refund(refund("r3", "c1", 200)).result().status())
                .isEqualTo(Status.REFUNDED);
        assertThat(ledger.refund(refund("r4", "c1", 1)).result().declineCode())
                .isEqualTo("refund_exceeds_captured");
    }

    @Test
    void aRepeatedRefundIsNotRefundedTwice() {
        captured("a1", "c1", "tok_visa", 600);

        ledger.refund(refund("r1", "c1", 400));
        var again = ledger.refund(refund("r1", "c1", 400));

        assertThat(again.result().status()).isEqualTo(Status.REFUNDED);
        assertThat(ledger.calls("r1")).isEqualTo(2);
        // only one 400 was refunded: 200 is still available
        assertThat(ledger.refund(refund("r2", "c1", 200)).result().status())
                .isEqualTo(Status.REFUNDED);
        assertThatThrownBy(() -> ledger.refund(refund("r1", "c1", 401)))
                .isInstanceOf(Ledger.ConflictException.class);
    }

    @Test
    void refundOfAnUnknownCaptureOrAnotherCurrencyIsDeclined() {
        assertThat(ledger.refund(refund("r1", "nope", 10)).result().declineCode())
                .isEqualTo("capture_not_found");
        captured("a1", "c1", "tok_visa", 600);
        assertThat(
                        ledger.refund(new Api.RefundRequest("r2", "c1", 10L, "USD"))
                                .result()
                                .declineCode())
                .isEqualTo("currency_mismatch");
        // an authorization's id is not a capture's
        assertThat(ledger.refund(refund("r3", "a1", 10)).result().declineCode())
                .isEqualTo("capture_not_found");
    }

    @Test
    void refundTokens() {
        captured("a1", "c1", "tok_refund_declined", 600);
        captured("a2", "c2", "tok_refund_timeout", 600);

        assertThat(ledger.refund(refund("r1", "c1", 10)).result().declineCode())
                .isEqualTo("refund_not_allowed");
        var slow = ledger.refund(refund("r2", "c2", 10));
        assertThat(slow.reply()).isEqualTo(Reply.SLOW);
        assertThat(ledger.status("r2"))
                .get()
                .extracting(Api.OperationResult::status)
                .isEqualTo(Status.REFUNDED); // done before the slow answer: the inquiry finds it
    }
}
