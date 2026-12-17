package com.paystream.authorization.acquirer;

import static org.assertj.core.api.Assertions.assertThat;

import com.paystream.authorization.acquirer.AcquirerOutcome.Approved;
import com.paystream.authorization.acquirer.AcquirerOutcome.Captured;
import com.paystream.authorization.acquirer.AcquirerOutcome.Declined;
import com.paystream.authorization.acquirer.AcquirerOutcome.Failed;
import com.paystream.authorization.acquirer.AcquirerOutcome.NotFound;
import com.paystream.authorization.acquirer.AcquirerOutcome.Refunded;
import com.paystream.authorization.acquirer.AcquirerOutcome.Unknown;
import com.paystream.authorization.acquirer.AcquirerOutcome.Voided;
import com.paystream.events.authorization.AcquirerOperation;
import com.paystream.events.authorization.OperationFailureCode;
import com.paystream.events.authorization.UnknownOutcomeReason;
import com.paystream.events.payment.CardBrand;
import java.io.IOException;
import java.net.ConnectException;
import java.net.UnknownHostException;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpTimeoutException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Design §2.5, row by row. The rule under test: when in doubt, UNKNOWN — never FAILED. */
class OutcomeClassifierTest {

    private static final String ID = "pay_01JG7A00000000000000000001:authorize:1";
    private static final AcquirerOperation AUTH = AcquirerOperation.AUTHORIZE;

    private static final String APPROVED =
            """
            {"request_id":"%s","operation":"AUTHORIZE","status":"APPROVED","amount":125000,
             "currency":"INR","authorization_code":"A1B2C3","acquirer_reference":"acq_123",
             "card":{"brand":"visa","last4":"4242"}}\
            """
                    .formatted(ID);

    @Test
    void approved() {
        assertThat(OutcomeClassifier.fromResponse(AUTH, ID, 200, APPROVED, false))
                .isEqualTo(
                        new Approved(125_000, "INR", "A1B2C3", "acq_123", CardBrand.VISA, "4242"));
    }

    @Test
    void declined() {
        String body =
                "{\"request_id\":\"%s\",\"status\":\"DECLINED\",\"decline_code\":\"do_not_honor\"}"
                        .formatted(ID);
        assertThat(OutcomeClassifier.fromResponse(AUTH, ID, 200, body, false))
                .isEqualTo(new Declined("do_not_honor"));
    }

    @Test
    void capturedAndVoided() {
        String captured =
                "{\"request_id\":\"%s\",\"status\":\"CAPTURED\",\"amount\":500,\"currency\":\"INR\","
                                .formatted(ID)
                        + "\"acquirer_reference\":\"acq_9\"}";
        assertThat(
                        OutcomeClassifier.fromResponse(
                                AcquirerOperation.CAPTURE, ID, 200, captured, false))
                .isEqualTo(new Captured(500, "INR", "acq_9"));
        String voided = "{\"request_id\":\"%s\",\"status\":\"VOIDED\"}".formatted(ID);
        assertThat(OutcomeClassifier.fromResponse(AcquirerOperation.VOID, ID, 200, voided, false))
                .isEqualTo(new Voided());
    }

    @Test
    void refunded() {
        String refunded =
                "{\"request_id\":\"%s\",\"status\":\"REFUNDED\",\"amount\":400,\"currency\":\"INR\","
                                .formatted(ID)
                        + "\"acquirer_reference\":\"acq_7\"}";
        assertThat(
                        OutcomeClassifier.fromResponse(
                                AcquirerOperation.REFUND, ID, 200, refunded, false))
                .isEqualTo(new Refunded(400, "INR", "acq_7"));
        // a refund answered with another operation's status is not trusted
        String captured =
                "{\"request_id\":\"%s\",\"status\":\"CAPTURED\",\"amount\":400,\"currency\":\"INR\","
                                .formatted(ID)
                        + "\"acquirer_reference\":\"acq_7\"}";
        assertThat(
                        OutcomeClassifier.fromResponse(
                                AcquirerOperation.REFUND, ID, 200, captured, false))
                .isInstanceOf(Unknown.class);
    }

    /** A 200 we can't trust is still "the bank did something": UNKNOWN, never FAILED. */
    @ParameterizedTest
    @ValueSource(
            strings = {
                "not json",
                "{}",
                "{\"request_id\":\"someone-else\",\"status\":\"APPROVED\"}",
                "{\"request_id\":\"" + ID + "\",\"status\":\"CAPTURED\"}", // wrong operation
                "{\"request_id\":\"" + ID + "\",\"status\":\"APPROVED\"}", // fields missing
            })
    void anUnreadable200IsUnknown(String body) {
        assertThat(OutcomeClassifier.fromResponse(AUTH, ID, 200, body, false))
                .isEqualTo(new Unknown(UnknownOutcomeReason.INVALID_RESPONSE));
    }

    @ParameterizedTest
    @ValueSource(ints = {500, 502, 503, 504})
    void a5xxIsUnknownBecauseTheBankMayHaveProcessedIt(int status) {
        assertThat(OutcomeClassifier.fromResponse(AUTH, ID, status, "", false))
                .isEqualTo(new Unknown(UnknownOutcomeReason.ACQUIRER_5XX));
    }

    @ParameterizedTest
    @ValueSource(ints = {400, 401, 409, 422})
    void a4xxOnAPostIsFailedBecauseTheBankRefusedTheRequest(int status) {
        assertThat(OutcomeClassifier.fromResponse(AUTH, ID, status, "{}", false))
                .isEqualTo(new Failed(OperationFailureCode.ACQUIRER_REJECTED_REQUEST));
    }

    @Test
    void anInquiryNotFoundIsNotFoundOnlyWhenTheBodySaysSo() {
        String notFound = "{\"request_id\":\"%s\",\"status\":\"NOT_FOUND\"}".formatted(ID);
        assertThat(OutcomeClassifier.fromResponse(AUTH, ID, 404, notFound, true))
                .isEqualTo(new NotFound());
        // A 404 from a proxy or a wrong path is not the bank saying "never seen it".
        assertThat(OutcomeClassifier.fromResponse(AUTH, ID, 404, "<html>", true))
                .isEqualTo(new Unknown(UnknownOutcomeReason.INVALID_RESPONSE));
        // An inquiry never changes anything at the bank, so its 4xx says nothing about the POST.
        assertThat(OutcomeClassifier.fromResponse(AUTH, ID, 401, "{}", true))
                .isEqualTo(new Unknown(UnknownOutcomeReason.INVALID_RESPONSE));
    }

    @Test
    void neverConnectedIsFailedForAPostAndUnknownForAnInquiry() {
        for (IOException e :
                new IOException[] {
                    new ConnectException("refused"),
                    new HttpConnectTimeoutException("connect timed out"),
                    new IOException("wrapped", new UnknownHostException("acquirer")),
                }) {
            assertThat(OutcomeClassifier.fromException(e, false))
                    .isEqualTo(new Failed(OperationFailureCode.ACQUIRER_UNREACHABLE));
            assertThat(OutcomeClassifier.fromException(e, true))
                    .isEqualTo(new Unknown(UnknownOutcomeReason.ACQUIRER_UNREACHABLE));
        }
    }

    @Test
    void sentButNoAnswerIsUnknown() {
        assertThat(OutcomeClassifier.fromException(new HttpTimeoutException("read"), false))
                .isEqualTo(new Unknown(UnknownOutcomeReason.TIMEOUT));
        assertThat(OutcomeClassifier.fromException(new IOException("reset by peer"), false))
                .isEqualTo(new Unknown(UnknownOutcomeReason.CONNECTION_RESET));
    }
}
