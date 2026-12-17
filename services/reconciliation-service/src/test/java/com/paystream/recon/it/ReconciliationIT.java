package com.paystream.recon.it;

import static com.paystream.recon.support.BankFiles.content;
import static com.paystream.recon.support.BankFiles.row;
import static org.assertj.core.api.Assertions.assertThat;

import com.paystream.common.id.IdPrefix;
import com.paystream.common.id.PublicIds;
import com.paystream.events.EventEnvelope;
import com.paystream.events.authorization.AcquirerOperation;
import com.paystream.events.authorization.Card;
import com.paystream.events.payment.CardBrand;
import com.paystream.events.reconciliation.DiscrepancyDetectedV1;
import com.paystream.events.reconciliation.DiscrepancyKind;
import com.paystream.events.reconciliation.OutcomeResolvedV1;
import com.paystream.events.reconciliation.ResolvedOutcome;
import com.paystream.recon.messaging.ReconTopics;
import com.paystream.recon.ops.ReconciliationEndpoint;
import com.paystream.recon.run.Reconciliation;
import com.paystream.recon.run.RunSummary;
import com.paystream.recon.support.AbstractReconIT;
import com.paystream.recon.support.BankFiles;
import com.paystream.recon.support.TestEvents;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/**
 * Files in, events in, discrepancies and resolutions out (phase-09 §8 "IT (recon)"): ingest once,
 * the trailer, the D+1 rule, and every result kind of §2.9 from crafted files and events.
 */
class ReconciliationIT extends AbstractReconIT {

    static final LocalDate D = LocalDate.parse("2030-01-10");
    static final Instant NOON = Instant.parse("2030-01-10T12:00:00Z");

    @Autowired Reconciliation reconciliation;
    @Autowired ReconciliationEndpoint endpoint;
    @Autowired MeterRegistry meters;

    final TestEvents p = new TestEvents();
    final String refundId = PublicIds.newId(IdPrefix.REFUND);

    private void file(LocalDate date, String... rows) {
        BankFiles.write(FILES, date, content(List.of(rows)));
    }

    private RunSummary ingestAndRun() {
        return reconciliation.ingestAndRun().orElseThrow();
    }

    private void awaitOperations(int n) {
        await(
                n + " of our operations projected",
                () ->
                        count(
                                        "SELECT COUNT(*) FROM our_operations WHERE request_id"
                                                + " LIKE ?",
                                        p.payment + ":%")
                                == n);
    }

    private String status(DiscrepancyKind kind, String requestId) {
        return jdbc
                .queryForList(
                        "SELECT status FROM discrepancies WHERE kind = ? AND request_id = ?",
                        String.class,
                        kind.name(),
                        requestId)
                .stream()
                .findFirst()
                .orElse("NONE");
    }

    private double open(DiscrepancyKind kind) {
        return meters.get("paystream.recon.discrepancies.open")
                .tag("kind", kind.name())
                .gauge()
                .value();
    }

    @Test
    void aDayWhereBankRepliesPaymentsAndBooksAgreeHasNoDiscrepancy() {
        publish(
                p.approved(125_000, NOON),
                p.captureSucceeded(125_000, NOON),
                p.captured(125_000, NOON),
                p.capturePosted(125_000, NOON),
                p.refundReply(1, 40_000, NOON),
                p.refundSucceeded(refundId, 1, 40_000, NOON),
                p.refundPosted(refundId, 40_000, NOON));
        awaitOperations(3);
        await("books projected", () -> count("SELECT COUNT(*) FROM ledger_postings") == 2);
        file(
                D,
                row(p.request("authorize", 1), "APPROVED", 125_000L, NOON),
                row(p.request("capture", 1), "SUCCEEDED", 125_000L, NOON),
                row(p.request("refund", 1), "SUCCEEDED", 40_000L, NOON));

        RunSummary run = ingestAndRun();

        assertThat(run.matched()).isEqualTo(3);
        assertThat(run.openAfter()).isZero();
        assertThat(count("SELECT COUNT(*) FROM file_records")).isEqualTo(3);
    }

    @Test
    void theSameFileTwiceIsIngestedOnceADifferentOneIsRefused() { // F9-f, F9-g
        file(D, row(p.request("authorize", 1), "APPROVED", 100L, NOON));
        ingestAndRun();
        double conflicts = rejected("conflict");

        BankFiles.write(
                FILES, D, content(List.of(row(p.request("authorize", 1), "APPROVED", 100L, NOON))));
        assertThat(reconciliation.ingestAndRun()).isEmpty(); // same bytes again: no-op

        file(D, row(p.request("authorize", 1), "APPROVED", 999L, NOON));
        assertThat(reconciliation.ingestAndRun()).isEmpty();

        assertThat(count("SELECT COUNT(*) FROM recon_files")).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT amount FROM file_records", Long.class))
                .isEqualTo(100L);
        assertThat(rejected("conflict")).isEqualTo(conflicts + 1);
    }

    @Test
    void aTruncatedFileIsRefusedAndLaterDaysWaitForIt() { // F9-h, P9-8 "in date order"
        file(D);
        ingestAndRun();
        String full = content(List.of(row(p.request("authorize", 1), "APPROVED", 100L, NOON)));
        BankFiles.write(FILES, D.plusDays(1), full.substring(0, full.indexOf("TRAILER")));
        file(D.plusDays(2));
        BankFiles.write(FILES, D.plusDays(3), content(List.of())); // then renamed below
        java.nio.file.Path part = FILES.resolve("activity-" + D.plusDays(3) + ".csv");
        part.toFile().renameTo(FILES.resolve("activity-" + D.plusDays(3) + ".csv.part").toFile());

        assertThat(reconciliation.ingestAndRun()).isEmpty();
        assertThat(meters.get("paystream.recon.files.waiting").gauge().value()).isEqualTo(1);
        assertThat(count("SELECT COUNT(*) FROM recon_files")).isEqualTo(1);
        assertThat(count("SELECT COUNT(*) FROM file_records")).isZero(); // nothing of it used

        BankFiles.write(FILES, D.plusDays(1), full); // the bank re-sends it whole
        RunSummary run = ingestAndRun();

        assertThat(run.upTo()).isEqualTo(D.plusDays(2)); // D+1 and D+2; the .part is ignored
        assertThat(meters.get("paystream.recon.files.waiting").gauge().value()).isZero();
    }

    @Test
    void aCaptureMissingFromItsDayAndTheNextIsReportedAndAnnouncedOnce() { // P9-8, F9-i
        publish(p.approved(100, NOON), p.captureSucceeded(100, NOON));
        awaitOperations(2);
        String capture = p.request("capture", 1);

        file(D, row(p.request("authorize", 1), "APPROVED", 100L, NOON));
        RunSummary first = ingestAndRun();
        assertThat(first.awaiting()).isEqualTo(1); // absent from D: proves nothing yet
        assertThat(status(DiscrepancyKind.MISSING_AT_BANK, capture)).isEqualTo("NONE");

        file(D.plusDays(1));
        ingestAndRun();
        assertThat(status(DiscrepancyKind.MISSING_AT_BANK, capture)).isEqualTo("OPEN");
        assertThat(open(DiscrepancyKind.MISSING_AT_BANK)).isEqualTo(1);

        reconciliation.rescan(); // seen again: the same row, no second event
        assertThat(count("SELECT COUNT(*) FROM discrepancies")).isEqualTo(1);
        List<EventEnvelope> announced =
                awaitEvents(
                        ReconTopics.RECONCILIATION_EVENTS, e -> p.payment.equals(e.aggregateId()));
        assertThat(announced).hasSize(1);
        EventEnvelope event = announced.getFirst();
        assertThat(event.merchantId()).isEqualTo(p.merchant);
        assertThat(event.aggregateVersion()).isZero();
        DiscrepancyDetectedV1 data = (DiscrepancyDetectedV1) event.data();
        assertThat(data.kind()).isEqualTo(DiscrepancyKind.MISSING_AT_BANK);
        assertThat(data.acquirerRequestId()).isEqualTo(capture);
        assertThat(data.businessDate()).isEqualTo(D.toString());
        assertThat(data.bankAmount()).isNull();
        assertThat(data.ourAmount()).isEqualTo(100L);
    }

    @Test
    void aLateLedgerEntryClosesItsDiscrepancy() {
        publish(p.approved(100, NOON), p.captureSucceeded(100, NOON), p.captured(100, NOON));
        awaitOperations(2);
        await("capture projected", () -> count("SELECT COUNT(*) FROM money_movements") == 1);
        String capture = p.request("capture", 1);
        file(
                D,
                row(p.request("authorize", 1), "APPROVED", 100L, NOON),
                row(capture, "SUCCEEDED", 100L, NOON));

        ingestAndRun();
        assertThat(status(DiscrepancyKind.MISSING_IN_LEDGER, capture)).isEqualTo("OPEN");

        publish(p.capturePosted(100, NOON));
        await("entry projected", () -> count("SELECT COUNT(*) FROM ledger_postings") == 1);
        RunSummary rescan = reconciliation.rescan();

        assertThat(rescan.closed()).isEqualTo(1);
        assertThat(status(DiscrepancyKind.MISSING_IN_LEDGER, capture)).isEqualTo("RESOLVED");
        assertThat(open(DiscrepancyKind.MISSING_IN_LEDGER)).isZero();
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> view =
                (List<Map<String, Object>>) endpoint.view().get("open_discrepancies");
        assertThat(view).isEmpty();
    }

    @Test
    void unknownOutcomesAreResolvedFromTheFiles() { // the 9c half of "UNKNOWN resolved from file"
        publish(
                p.unknown(AcquirerOperation.AUTHORIZE, 1, NOON),
                p.unknown(AcquirerOperation.CAPTURE, 1, NOON));
        awaitOperations(2);

        file(D, row(p.request("authorize", 1), "APPROVED", 100L, NOON));
        assertThat(ingestAndRun().resolved()).isEqualTo(1);
        file(D.plusDays(1));
        assertThat(ingestAndRun().resolved()).isEqualTo(1);

        assertThat(
                        jdbc.queryForList(
                                "SELECT CONCAT(operation, '=', outcome) FROM resolutions"
                                        + " ORDER BY operation",
                                String.class))
                .containsExactly("authorize=SUCCEEDED", "capture=NOT_PROCESSED");
        assertThat(count("SELECT COUNT(*) FROM discrepancies")).isZero();
        assertThat(count("SELECT COUNT(*) FROM resolutions WHERE emitted_at IS NULL")).isZero();

        // 9d: each announced once, with what payment-service needs to act on it
        List<OutcomeResolvedV1> announced =
                awaitEvents(
                                ReconTopics.RECONCILIATION_EVENTS,
                                e ->
                                        p.payment.equals(e.aggregateId())
                                                && e.data() instanceof OutcomeResolvedV1)
                        .stream()
                        .map(e -> (OutcomeResolvedV1) e.data())
                        .toList();
        assertThat(announced).hasSize(2);
        OutcomeResolvedV1 approval =
                announced.stream()
                        .filter(r -> r.operation() == AcquirerOperation.AUTHORIZE)
                        .findFirst()
                        .orElseThrow();
        assertThat(approval.outcome()).isEqualTo(ResolvedOutcome.SUCCEEDED);
        assertThat(approval.amount()).isEqualTo(100L);
        assertThat(approval.authorizationCode()).isEqualTo("A1B2C3");
        assertThat(approval.card()).isEqualTo(new Card(CardBrand.VISA, "4242"));
        assertThat(approval.acquirerReference()).isEqualTo("acq_authorize");
        OutcomeResolvedV1 never =
                announced.stream()
                        .filter(r -> r.operation() == AcquirerOperation.CAPTURE)
                        .findFirst()
                        .orElseThrow();
        assertThat(never.outcome()).isEqualTo(ResolvedOutcome.NOT_PROCESSED);
        assertThat(never.amount()).isNull();
        assertThat(never.businessDate()).isEqualTo(D.toString());
    }

    @Test
    void whatTheBankDidThatWeGotWrongIsReported() { // MISSING_AT_US, AMOUNT_MISMATCH
        publish(
                p.declined(NOON), // F9-j: the bank approved it
                p.refundReply(1, 40_000, NOON),
                p.refundSucceeded(refundId, 1, 39_000, NOON), // payments recorded less
                p.refundPosted(refundId, 39_000, NOON));
        awaitOperations(2);
        await("refund projected", () -> count("SELECT COUNT(*) FROM ledger_postings") == 1);
        file(
                D,
                row(p.request("authorize", 1), "APPROVED", 100_000L, NOON),
                row(p.request("refund", 1), "SUCCEEDED", 40_000L, NOON));

        RunSummary run = ingestAndRun();

        assertThat(run.opened()).isEqualTo(2);
        assertThat(status(DiscrepancyKind.MISSING_AT_US, p.request("authorize", 1)))
                .isEqualTo("OPEN");
        assertThat(run.announced()).isEqualTo(1); // the declined authorization: void its hold
        assertThat(
                        jdbc.queryForMap(
                                "SELECT bank_amount, our_amount, refund_id IS NOT NULL AS"
                                        + " has_refund FROM discrepancies WHERE kind ="
                                        + " 'AMOUNT_MISMATCH'"))
                .containsEntry("bank_amount", 40_000L)
                .containsEntry("our_amount", 39_000L)
                .containsEntry("has_refund", 1L);
    }

    @Test
    void aFinalAnswerIsNeverUndoneByALateUnknownOrARedelivery() {
        EventEnvelope succeeded = p.captureSucceeded(100, NOON);
        // the answer, its redelivery, then an UNKNOWN that arrives late (a slower retry's reply)
        publish(succeeded, succeeded, p.unknown(AcquirerOperation.CAPTURE, 1, NOON.plusSeconds(5)));
        publish(p.approved(100, NOON)); // after the three: once it's in, they were handled
        awaitOperations(2);
        await(
                "the late unknown handled",
                () ->
                        meters.find("paystream.recon.events.projected")
                                        .tag("type", "authorization.operation_outcome_unknown")
                                        .counter()
                                != null);

        assertThat(
                        jdbc.queryForObject(
                                "SELECT CONCAT(status, '/', amount) FROM our_operations"
                                        + " WHERE request_id = ?",
                                String.class,
                                p.request("capture", 1)))
                .isEqualTo("SUCCEEDED/100");
    }

    private double rejected(String reason) {
        var counter = meters.find("paystream.recon.files.rejected").tag("reason", reason).counter();
        return counter == null ? 0 : counter.count();
    }
}
