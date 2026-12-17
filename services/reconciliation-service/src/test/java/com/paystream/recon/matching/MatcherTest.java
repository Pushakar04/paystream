package com.paystream.recon.matching;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

import com.paystream.common.id.IdPrefix;
import com.paystream.common.id.PublicIds;
import com.paystream.events.reconciliation.DiscrepancyKind;
import com.paystream.recon.matching.Snapshot.BankRecord;
import com.paystream.recon.matching.Snapshot.OurOperation;
import com.paystream.recon.matching.Snapshot.Outcome;
import com.paystream.recon.matching.Snapshot.RefundMovement;
import com.paystream.recon.projection.Fact.OurStatus;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** Every rule of phase-09 §2.9 and §2.10, one snapshot at a time. */
class MatcherTest {

    static final LocalDate D = LocalDate.parse("2030-01-10");

    final String payment = PublicIds.newId(IdPrefix.PAYMENT);
    final UUID paymentId = PublicIds.decode(IdPrefix.PAYMENT, payment);
    final UUID refundId = PublicIds.decode(IdPrefix.REFUND, PublicIds.newId(IdPrefix.REFUND));
    final String auth = payment + ":authorize:1";
    final String capture = payment + ":capture:1";
    final String refund = payment + ":refund:1";

    LocalDate lastFile = D;
    final Map<String, BankRecord> bank = new HashMap<>();
    final Map<String, OurOperation> ours = new HashMap<>();
    final Map<UUID, Long> captures = new HashMap<>();
    final Map<String, RefundMovement> refunds = new HashMap<>();
    final Map<UUID, Long> capturePostings = new HashMap<>();
    final Map<UUID, Long> refundPostings = new HashMap<>();
    final Map<String, Outcome> resolved = new HashMap<>();

    void bank(String request, String status, Long amount) {
        bank.put(
                request,
                new BankRecord(request, paymentId, request.split(":")[1], status, amount, D));
    }

    void ours(String request, OurStatus status, Long amount, LocalDate day) {
        ours.put(
                request,
                new OurOperation(request, paymentId, request.split(":")[1], status, amount, day));
    }

    void ours(String request, OurStatus status, Long amount) {
        ours(request, status, amount, D);
    }

    /** A capture and a refund that bank, replies, payments and books all agree on. */
    void allAgree() {
        bank(auth, "APPROVED", 100L);
        ours(auth, OurStatus.SUCCEEDED, 100L);
        bank(capture, "SUCCEEDED", 100L);
        ours(capture, OurStatus.SUCCEEDED, 100L);
        captures.put(paymentId, 100L);
        capturePostings.put(paymentId, 100L);
        bank(refund, "SUCCEEDED", 40L);
        ours(refund, OurStatus.SUCCEEDED, 40L);
        refunds.put(refund, new RefundMovement(refundId, 40L));
        refundPostings.put(refundId, 40L);
    }

    MatchResult match() {
        return Matcher.match(
                new Snapshot(
                        D,
                        lastFile,
                        bank,
                        ours,
                        captures,
                        refunds,
                        capturePostings,
                        refundPostings,
                        resolved));
    }

    @Test
    void whenEveryoneAgreesNothingIsReported() {
        allAgree();

        MatchResult r = match();

        assertThat(r.findings()).isEmpty();
        assertThat(r.resolutions()).isEmpty();
        assertThat(r.matched()).isEqualTo(3);
    }

    @Test
    void theBankSucceededAndWeDidNotKnow() { // MISSING_AT_US
        bank(auth, "APPROVED", 100L);
        ours(auth, OurStatus.DECLINED, null); // F9-j: we marked it declined
        bank(capture, "SUCCEEDED", 100L); // no reply at all

        MatchResult r = match();

        // the declined authorization is also resolved, so payment-service voids the payer's hold
        assertThat(r.resolutions())
                .singleElement()
                .extracting(Resolution::requestId, Resolution::outcome)
                .containsExactly(auth, Outcome.SUCCEEDED);
        resolved.put(auth, Outcome.SUCCEEDED);
        assertThat(match().resolutions()).isEmpty(); // once
        assertThat(r.findings())
                .extracting(Finding::kind, Finding::requestId)
                .containsExactlyInAnyOrder(
                        tuple(DiscrepancyKind.MISSING_AT_US, auth),
                        tuple(DiscrepancyKind.MISSING_AT_US, capture));
    }

    @Test
    void weSaySucceededTheBankDeclined() {
        bank(capture, "DECLINED", 100L);
        ours(capture, OurStatus.SUCCEEDED, 100L);

        assertThat(match().findings())
                .singleElement()
                .extracting(Finding::kind)
                .isEqualTo(DiscrepancyKind.MISSING_AT_BANK);
    }

    @Test
    void notInTheFileIsJudgedOnlyAfterTheNextDaysFile() { // P9-8, F9-i
        ours(capture, OurStatus.SUCCEEDED, 100L);

        MatchResult sameDay = match();
        assertThat(sameDay.findings()).isEmpty();
        assertThat(sameDay.awaiting()).isEqualTo(1);

        lastFile = D.plusDays(1);
        MatchResult nextDay = match();
        assertThat(nextDay.awaiting()).isZero();
        assertThat(nextDay.findings())
                .singleElement()
                .satisfies(f -> {
                    assertThat(f.kind()).isEqualTo(DiscrepancyKind.MISSING_AT_BANK);
                    assertThat(f.bankAmount()).isNull();
                    assertThat(f.ourAmount()).isEqualTo(100L);
                    assertThat(f.businessDate()).isEqualTo(D);
                });
    }

    @Test
    void sentJustBeforeMidnightAndFiledTheNextDayIsNoDiscrepancy() { // §2.10 t0..t2
        ours(capture, OurStatus.SUCCEEDED, 100L, D);
        bank.put(
                capture,
                new BankRecord(capture, paymentId, "capture", "SUCCEEDED", 100L, D.plusDays(1)));
        captures.put(paymentId, 100L);
        capturePostings.put(paymentId, 100L);
        lastFile = D.plusDays(1);

        assertThat(match().findings()).isEmpty();
    }

    @Test
    void operationsBeforeTheFirstFileAreOutOfScope() {
        ours(capture, OurStatus.SUCCEEDED, 100L, D.minusDays(5));
        lastFile = D.plusDays(3);

        assertThat(match().findings()).isEmpty();
        assertThat(match().awaiting()).isZero();
    }

    @Test
    void declinedAndFailedOperationsAbsentFromTheFileAreFine() {
        ours(auth, OurStatus.DECLINED, null);
        ours(capture, OurStatus.FAILED, null);
        lastFile = D.plusDays(1);

        assertThat(match().findings()).isEmpty();
    }

    /**
     * Phase 11 (P11-4): the bank never received try 1 of a refund (FAILED at us, absent from its
     * file); try 2, {@code refund:1001}, went through. Matched by the try's own request id, nothing
     * to report.
     */
    @Test
    void aRefundSentAgainMatchesByTheTryThatWentThrough() {
        String secondTry = payment + ":refund:1001";
        ours(refund, OurStatus.FAILED, null);
        bank(secondTry, "SUCCEEDED", 40L);
        ours(secondTry, OurStatus.SUCCEEDED, 40L);
        refunds.put(secondTry, new RefundMovement(refundId, 40L));
        refundPostings.put(refundId, 40L);
        lastFile = D.plusDays(1);

        MatchResult r = match();

        assertThat(r.findings()).isEmpty();
        assertThat(r.matched()).isEqualTo(1);
    }

    @Test
    void anUnknownTheBankAnsweredIsResolvedOnce() {
        bank(auth, "APPROVED", 100L);
        ours(auth, OurStatus.UNKNOWN, null);
        bank(capture, "DECLINED", 100L);
        ours(capture, OurStatus.UNKNOWN, null);

        MatchResult r = match();

        assertThat(r.findings()).isEmpty();
        assertThat(r.resolutions())
                .extracting(Resolution::requestId, Resolution::outcome)
                .containsExactlyInAnyOrder(
                        tuple(auth, Outcome.SUCCEEDED), tuple(capture, Outcome.DECLINED));
        assertThat(r.matched()).isZero();

        resolved.put(auth, Outcome.SUCCEEDED);
        resolved.put(capture, Outcome.DECLINED);
        assertThat(match().resolutions()).isEmpty(); // recorded by an earlier run
    }

    @Test
    void anUnknownTheBankNeverProcessedIsResolvedNotProcessed() {
        ours(refund, OurStatus.UNKNOWN, null);

        assertThat(match().resolutions()).isEmpty(); // D+1 not in yet

        lastFile = D.plusDays(1);
        assertThat(match().resolutions())
                .singleElement()
                .extracting(Resolution::outcome)
                .isEqualTo(Outcome.NOT_PROCESSED);
    }

    @Test
    void aResolvedCaptureIsCheckedForMoneyFromTheNextRun() {
        bank(capture, "SUCCEEDED", 100L);
        ours(capture, OurStatus.UNKNOWN, null);

        assertThat(match().findings()).isEmpty(); // this run: resolve, no money expected yet

        resolved.put(capture, Outcome.SUCCEEDED);
        assertThat(match().findings())
                .singleElement()
                .extracting(Finding::kind)
                .isEqualTo(DiscrepancyKind.MISSING_AT_US); // payment-service never moved it

        captures.put(paymentId, 100L);
        capturePostings.put(paymentId, 100L);
        assertThat(match().findings()).isEmpty();
    }

    @Test
    void moneyTheBankAndWeAgreeOnMustBeInPaymentsAndInTheBooks() {
        allAgree();
        captures.remove(paymentId);
        refundPostings.remove(refundId);

        assertThat(match().findings())
                .extracting(Finding::kind, Finding::requestId, Finding::refundId)
                .containsExactlyInAnyOrder(
                        tuple(DiscrepancyKind.MISSING_AT_US, capture, null),
                        tuple(DiscrepancyKind.MISSING_IN_LEDGER, refund, refundId));
    }

    @Test
    void anyAmountThatDiffersFromTheBanksIsAMismatch() {
        allAgree();
        ours(auth, OurStatus.SUCCEEDED, 90L);
        capturePostings.put(paymentId, 99L);
        refunds.put(refund, new RefundMovement(refundId, 41L));
        refundPostings.put(refundId, 41L);

        assertThat(match().findings())
                .allSatisfy(f -> assertThat(f.kind()).isEqualTo(DiscrepancyKind.AMOUNT_MISMATCH))
                .extracting(Finding::requestId, Finding::bankAmount, Finding::ourAmount)
                .containsExactlyInAnyOrder(
                        tuple(auth, 100L, 90L),
                        tuple(capture, 100L, 99L),
                        tuple(refund, 40L, 41L)); // first only
    }
}
