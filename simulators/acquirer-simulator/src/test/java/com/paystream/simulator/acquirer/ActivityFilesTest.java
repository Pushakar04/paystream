package com.paystream.simulator.acquirer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.paystream.simulator.acquirer.Api.AuthorizeRequest;
import com.paystream.simulator.acquirer.Api.CaptureRequest;
import com.paystream.simulator.acquirer.Api.RefundRequest;
import com.paystream.simulator.acquirer.Api.Status;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Phase 9 design §2.7: the activity file is the bank's report and its memory. */
class ActivityFilesTest {

    private static final Instant T = Instant.parse("2026-12-20T10:15:30.123Z");
    private static final LocalDate D = LocalDate.parse("2026-12-20");

    @TempDir Path dir;

    private static ActivityFiles.Record record(String id, String status, Long amount, Instant at) {
        return new ActivityFiles.Record(
                id, "capture", status, amount, "INR", "acq_1", at, null, null, null, null, "p",
                "h");
    }

    @Test
    void appendThenCloseWritesHeaderLinesAndTrailerUnderTheFinalName() throws Exception {
        ActivityFiles files = new ActivityFiles(dir);
        files.append(record("pay_1:capture:1", "SUCCEEDED", 125_000L, T));
        files.append(record("pay_2:capture:1", "DECLINED", null, T.plusSeconds(1)));
        assertThat(dir.resolve("activity-2026-12-20.csv.part")).exists();
        assertThat(dir.resolve("activity-2026-12-20.csv"))
                .doesNotExist(); // a reader sees nothing yet

        Path closed = files.close(D);

        assertThat(closed.getFileName().toString()).isEqualTo("activity-2026-12-20.csv");
        assertThat(dir.resolve("activity-2026-12-20.csv.part")).doesNotExist();
        List<String> lines = Files.readAllLines(closed);
        assertThat(lines).hasSize(4);
        assertThat(lines.getFirst()).isEqualTo(ActivityFiles.HEADER);
        assertThat(lines.get(1))
                .startsWith(
                        "pay_1:capture:1,capture,SUCCEEDED,125000,INR,acq_1,2026-12-20T10:15:30.123Z");
        assertThat(lines.getLast()).isEqualTo("TRAILER,2,125000");
        assertThat(files.close(D)).isEqualTo(closed); // closing twice: nothing more
    }

    /** §2.10: after the cut-off, the operation belongs to the next open day. */
    @Test
    void anOperationAfterItsDayWasClosedGoesToTheNextDay() {
        ActivityFiles files = new ActivityFiles(dir);
        files.close(D);

        LocalDate filed = files.append(record("late", "SUCCEEDED", 1L, T));

        assertThat(filed).isEqualTo(D.plusDays(1));
        assertThat(dir.resolve("activity-2026-12-21.csv.part")).exists();
    }

    @Test
    void anEmptyDayStillGetsAFileAndDaysCloseInOrder() throws Exception {
        ActivityFiles files = new ActivityFiles(dir);
        assertThat(Files.readAllLines(files.close(D)))
                .containsExactly(ActivityFiles.HEADER, "TRAILER,0,0");
        assertThatThrownBy(() -> files.close(D.minusDays(1)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("in order");
    }

    @Test
    void closeBeforeSealsOnlyPastDays() {
        ActivityFiles files = new ActivityFiles(dir);
        assertThat(files.closeBefore(D)).isEmpty(); // nothing ever happened: nothing to seal
        files.append(record("a", "SUCCEEDED", 1L, T));
        files.append(record("b", "SUCCEEDED", 2L, T.plusSeconds(86_400)));

        assertThat(files.closeBefore(D.plusDays(1)))
                .map(p -> p.getFileName().toString())
                .contains("activity-2026-12-20.csv");
        assertThat(dir.resolve("activity-2026-12-21.csv.part")).exists();
        assertThat(files.closeBefore(D.plusDays(1))).isEmpty();
    }

    /** A quiet day still gets its file: reconciliation waits for every date (phase-09 §2.10). */
    @Test
    void daysWithoutActivityAreSealedEmptyNotSkipped() throws Exception {
        ActivityFiles files = new ActivityFiles(dir);
        files.append(record("a", "SUCCEEDED", 1L, T));
        files.close(D);

        files.closeBefore(D.plusDays(4)); // three quiet days

        for (int i = 1; i <= 3; i++) {
            assertThat(Files.readAllLines(dir.resolve("activity-" + D.plusDays(i) + ".csv")))
                    .containsExactly(ActivityFiles.HEADER, "TRAILER,0,0");
        }
        assertThat(files.lastClosed()).contains(D.plusDays(3));

        files.append(record("b", "SUCCEEDED", 5L, T.plusSeconds(6 * 86_400)));
        files.close(D.plusDays(6)); // closing a later day seals the one before it first
        assertThat(dir.resolve("activity-" + D.plusDays(4) + ".csv")).exists();
        assertThat(dir.resolve("activity-" + D.plusDays(5) + ".csv")).exists();
        assertThat(Files.readAllLines(dir.resolve("activity-" + D.plusDays(6) + ".csv")).getLast())
                .isEqualTo("TRAILER,1,5");
    }

    /** A restart reads open and closed days back, and continues the open day's totals. */
    @Test
    void aNewInstanceSeesEverythingFiledAndKeepsCounting() throws Exception {
        ActivityFiles first = new ActivityFiles(dir);
        first.append(record("a", "SUCCEEDED", 10L, T));
        first.close(D);
        first.append(record("b", "SUCCEEDED", 20L, T.plusSeconds(86_400)));

        ActivityFiles second = new ActivityFiles(dir);
        second.append(record("c", "SUCCEEDED", 30L, T.plusSeconds(86_401)));

        assertThat(second.readAll())
                .extracting(ActivityFiles.Record::requestId)
                .containsExactly("a", "b", "c");
        assertThat(second.lastClosed()).contains(D);
        assertThat(Files.readAllLines(second.close(D.plusDays(1))).getLast())
                .isEqualTo("TRAILER,2,50");
    }

    @Test
    void aValueWithACommaIsRefused() {
        ActivityFiles files = new ActivityFiles(dir);
        assertThatThrownBy(() -> files.append(record("a,b", "SUCCEEDED", 1L, T)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    // --- the simulator's memory (§2.7, F9-l) ---------------------------------------------------

    private Ledger bank(Instant now) {
        return new Ledger(new Random(7), new ActivityFiles(dir), Clock.fixed(now, ZoneOffset.UTC));
    }

    @Test
    void aRestartedBankRemembersWhatItDid() {
        Ledger before = bank(T);
        var approved =
                before.authorize(
                        new AuthorizeRequest("pay_1:authorize:1", 125_000L, "INR", "tok_visa"));
        before.capture(new CaptureRequest("pay_1:capture:1", "pay_1:authorize:1", 125_000L, "INR"));
        before.refund(new RefundRequest("pay_1:refund:1", "pay_1:capture:1", 100_000L, "INR"));
        before.authorize(
                new AuthorizeRequest(
                        "pay_2:authorize:1", 5_000L, "INR", "tok_decline_do_not_honor"));

        Ledger after = bank(T.plusSeconds(60));
        assertThat(after.restore()).isEqualTo(4);

        // the inquiry sees exactly what the original call answered
        assertThat(after.status("pay_1:authorize:1")).contains(approved.result());
        assertThat(after.status("pay_2:authorize:1").orElseThrow().status())
                .isEqualTo(Status.DECLINED);
        // a repeated request is still answered from the books, not done again
        var again =
                after.authorize(
                        new AuthorizeRequest("pay_1:authorize:1", 125_000L, "INR", "tok_visa"));
        assertThat(again.result()).isEqualTo(approved.result());
        // ... and a reused id with other content is still a conflict
        assertThatThrownBy(() ->
                        after.authorize(
                                new AuthorizeRequest("pay_1:authorize:1", 1L, "INR", "tok_visa")))
                .isInstanceOf(Ledger.ConflictException.class);
        // the books' rules hold across the restart: one capture, refunds within the capture
        assertThat(
                        after.capture(
                                        new CaptureRequest(
                                                "pay_1:capture:2", "pay_1:authorize:1", 1L, "INR"))
                                .result()
                                .declineCode())
                .isEqualTo("already_captured");
        assertThat(
                        after.refund(
                                        new RefundRequest(
                                                "pay_1:refund:2",
                                                "pay_1:capture:1",
                                                30_000L,
                                                "INR"))
                                .result()
                                .declineCode())
                .isEqualTo("refund_exceeds_captured");
        assertThat(
                        after.refund(
                                        new RefundRequest(
                                                "pay_1:refund:3",
                                                "pay_1:capture:1",
                                                25_000L,
                                                "INR"))
                                .result()
                                .status())
                .isEqualTo(Status.REFUNDED);
    }

    @Test
    void whatIsNotProcessedIsNotFiled() {
        Ledger bank = bank(T);
        bank.authorize(
                new AuthorizeRequest("pay_9:authorize:1", 1L, "INR", "tok_timeout_not_processed"));
        assertThat(new ActivityFiles(dir).readAll()).isEmpty();
    }
}
