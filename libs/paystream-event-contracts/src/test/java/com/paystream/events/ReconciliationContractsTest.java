package com.paystream.events;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.paystream.events.authorization.AcquirerOperation;
import com.paystream.events.reconciliation.DiscrepancyDetectedV1;
import com.paystream.events.reconciliation.DiscrepancyKind;
import com.paystream.events.reconciliation.OutcomeResolvedV1;
import com.paystream.events.reconciliation.ResolvedOutcome;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import org.junit.jupiter.api.Test;

/** {@code reconciliation.discrepancy_detected} and its topic (Phase 9 §5.2, as built §14). */
class ReconciliationContractsTest {

    private static final Instant NOW = Instant.parse("2026-12-21T00:05:12.004Z");

    private static DiscrepancyDetectedV1 detected(String requestId, String businessDate) {
        return new DiscrepancyDetectedV1(
                DiscrepancyKind.MISSING_AT_BANK,
                Fixtures.PAYMENT,
                requestId,
                null,
                businessDate,
                null,
                125_000L,
                NOW);
    }

    @Test
    void theRequestIdMustBeThePaymentsAndTheDateADay() {
        assertThat(detected(Fixtures.CAPTURE_1, "2026-12-20").businessDate())
                .isEqualTo("2026-12-20");
        assertThatThrownBy(() -> detected("pay_other:capture:1", "2026-12-20"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> detected(Fixtures.CAPTURE_1, "2026-12-32"))
                .hasMessageContaining("business_date");
        assertThatThrownBy(() -> detected(Fixtures.CAPTURE_1, "2026-12-20T00:00:00Z"))
                .hasMessageContaining("business_date");
    }

    @Test
    void aKindThisBuildDoesNotKnowReadsAsUnknown() {
        EventCodec codec = new EventCodec();
        String json =
                new String(
                                codec.encode(Fixtures.envelope(EventType.DISCREPANCY_DETECTED_V1)),
                                StandardCharsets.UTF_8)
                        .replace("\"MISSING_IN_LEDGER\"", "\"DUPLICATE_AT_BANK\"");

        var decoded = (DecodeResult.Decoded) codec.decode(json.getBytes(StandardCharsets.UTF_8));

        assertThat(((DiscrepancyDetectedV1) decoded.envelope().data()).kind())
                .isEqualTo(DiscrepancyKind.UNKNOWN);
    }

    @Test
    void reconciliationEventsAreKeyedByPayment() {
        assertThat(Topics.RECONCILIATION_EVENTS)
                .isEqualTo(
                        new TopicSpec(
                                "paystream.reconciliation.events.v1",
                                3,
                                Duration.ofDays(7),
                                TopicSpec.CleanupPolicy.DELETE,
                                TopicSpec.KeyStrategy.AGGREGATE_ID));
        assertThat(
                        Topics.RECONCILIATION_EVENTS.keyFor(
                                Fixtures.envelope(EventType.DISCREPANCY_DETECTED_V1)))
                .isEqualTo(Fixtures.PAYMENT);
    }

    private static OutcomeResolvedV1 resolved(
            AcquirerOperation op, String requestId, ResolvedOutcome outcome, Long amount) {
        return new OutcomeResolvedV1(
                Fixtures.PAYMENT,
                op,
                requestId,
                outcome,
                "2026-12-20",
                amount,
                amount == null ? null : "INR",
                amount == null ? null : "acq_1",
                null,
                null,
                outcome == ResolvedOutcome.DECLINED ? "insufficient_funds" : null,
                NOW);
    }

    @Test
    void aSuccessCarriesWhatTheReplyWouldHave() {
        assertThat(
                        resolved(
                                        AcquirerOperation.CAPTURE,
                                        Fixtures.CAPTURE_1,
                                        ResolvedOutcome.SUCCEEDED,
                                        100L)
                                .amount())
                .isEqualTo(100L);
        assertThatThrownBy(() ->
                        resolved(
                                AcquirerOperation.REFUND,
                                Fixtures.REFUND_1,
                                ResolvedOutcome.SUCCEEDED,
                                null))
                .hasMessageContaining("needs amount");
        assertThatThrownBy( // an approval without its code and card can't make a payment AUTHORIZED
                        () ->
                                resolved(
                                        AcquirerOperation.AUTHORIZE,
                                        Fixtures.AUTHORIZE_1,
                                        ResolvedOutcome.SUCCEEDED,
                                        100L))
                .hasMessageContaining("authorization_code and card");
        assertThat(
                        resolved(
                                        AcquirerOperation.REFUND,
                                        Fixtures.REFUND_1,
                                        ResolvedOutcome.NOT_PROCESSED,
                                        null)
                                .declineCode())
                .isNull();
        assertThat(
                        resolved(
                                        AcquirerOperation.VOID,
                                        Fixtures.VOID_1,
                                        ResolvedOutcome.SUCCEEDED,
                                        null)
                                .operation())
                .isEqualTo(AcquirerOperation.VOID); // a void moves no money: nothing to carry
    }

    @Test
    void theRequestIdMustBeForTheOperation() {
        assertThatThrownBy(() ->
                        resolved(
                                AcquirerOperation.CAPTURE,
                                Fixtures.REFUND_1,
                                ResolvedOutcome.DECLINED,
                                null))
                .hasMessageContaining("operation 'capture'");
    }

    @Test
    void anOutcomeThisBuildDoesNotKnowReadsAsUnknown() {
        EventCodec codec = new EventCodec();
        String json =
                new String(
                                codec.encode(Fixtures.envelope(EventType.OUTCOME_RESOLVED_V1)),
                                StandardCharsets.UTF_8)
                        .replace("\"SUCCEEDED\"", "\"PARTIALLY_SUCCEEDED\"");

        var decoded = (DecodeResult.Decoded) codec.decode(json.getBytes(StandardCharsets.UTF_8));

        assertThat(((OutcomeResolvedV1) decoded.envelope().data()).outcome())
                .isEqualTo(ResolvedOutcome.UNKNOWN);
    }
}
