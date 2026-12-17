package com.paystream.recon.ingest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.paystream.common.id.IdPrefix;
import com.paystream.common.id.PublicIds;
import com.paystream.recon.support.BankFiles;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import org.junit.jupiter.api.Test;

class ActivityFileParserTest {

    static final LocalDate D = LocalDate.parse("2030-01-10");
    static final Instant T = Instant.parse("2030-01-10T10:15:30.123Z");
    static final String PAY = PublicIds.newId(IdPrefix.PAYMENT);

    static final String AUTH = BankFiles.row(PAY + ":authorize:1", "APPROVED", 125_000L, T);
    static final String CAPTURE = BankFiles.row(PAY + ":capture:1", "SUCCEEDED", 125_000L, T);
    static final String VOID = BankFiles.row(PAY + ":void:1", "SUCCEEDED", null, T);

    private static ActivityFile parse(String content) {
        return ActivityFileParser.parse(D, content.getBytes(StandardCharsets.UTF_8));
    }

    @Test
    void aGoodFileIsReadWhole() {
        ActivityFile file = parse(BankFiles.content(List.of(AUTH, CAPTURE, VOID)));

        assertThat(file.records()).hasSize(3);
        assertThat(file.amountSum()).isEqualTo(250_000);
        FileRecord capture = file.records().get(1);
        assertThat(capture.requestId()).isEqualTo(PAY + ":capture:1");
        assertThat(capture.paymentId()).isEqualTo(PAY);
        assertThat(capture.operation()).isEqualTo("capture");
        assertThat(capture.bankSucceeded()).isTrue();
        assertThat(capture.processedAt()).isEqualTo(T);
        assertThat(file.records().get(2).amount()).isNull(); // a void has no amount
        FileRecord auth = file.records().getFirst();
        assertThat(auth.authorizationCode()).isEqualTo("A1B2C3");
        assertThat(auth.cardBrand()).isEqualTo("visa");
        assertThat(auth.cardLast4()).isEqualTo("4242");
        assertThat(capture.authorizationCode()).isNull();
        assertThat(file.sha256()).hasSize(64);
    }

    @Test
    void windowsLineEndingsAreFine() {
        String crlf = BankFiles.content(List.of(AUTH)).replace("\n", "\r\n");

        assertThat(parse(crlf).records()).hasSize(1);
    }

    @Test
    void aQuietDayIsAnEmptyFileNotAnError() {
        assertThat(parse(BankFiles.content(List.of())).records()).isEmpty();
    }

    @Test
    void aTruncatedFileIsRefusedWhole() { // F9-h
        String full = BankFiles.content(List.of(AUTH, CAPTURE));
        String cut = full.substring(0, full.indexOf("TRAILER"));

        assertThatThrownBy(() -> parse(cut)).hasMessageContaining("no trailer");
        assertThatThrownBy(() -> parse(full.substring(0, full.length() - 30)))
                .isInstanceOf(MalformedActivityFileException.class);
    }

    @Test
    void theTrailerMustMatchTheRows() {
        String good = BankFiles.content(List.of(AUTH, CAPTURE));

        assertThatThrownBy(() -> parse(good.replace("TRAILER,2,", "TRAILER,3,")))
                .hasMessageContaining("trailer says 3 records");
        assertThatThrownBy(() -> parse(good.replace(",250000\n", ",250001\n")))
                .hasMessageContaining("summing to 250001");
        String missingRow = BankFiles.content(List.of(AUTH, CAPTURE)).replace(CAPTURE + "\n", "");
        assertThatThrownBy(() -> parse(missingRow))
                .isInstanceOf(MalformedActivityFileException.class);
    }

    @Test
    void anyBadRowRefusesTheFile() {
        assertThatThrownBy(() -> parse("not,the,header\nTRAILER,0,0\n"))
                .hasMessageContaining("header");
        assertThatThrownBy(() -> parse(BankFiles.content(List.of(AUTH + ",extra"))))
                .hasMessageContaining("expected 13 fields");
        assertThatThrownBy(() -> parse(BankFiles.content(List.of(AUTH, AUTH))))
                .hasMessageContaining("appears twice");
        assertThatThrownBy(
                        () -> parse(BankFiles.content(List.of(AUTH.replace("APPROVED", "MAYBE")))))
                .hasMessageContaining("unknown status");
        assertThatThrownBy(() ->
                        parse(BankFiles.content(List.of(AUTH.replace(",authorize,", ",capture,")))))
                .hasMessageContaining("not for operation");
        assertThatThrownBy(() -> parse(BankFiles.content(List.of(AUTH.replace(PAY, "pay_nope")))))
                .hasMessageContaining("request id");
        assertThatThrownBy(() -> parse(BankFiles.content(List.of(AUTH)) + "late,row\n"))
                .hasMessageContaining("no trailer"); // nothing may follow the trailer
    }

    @Test
    void onlyClosedFilesHaveABusinessDate() {
        assertThat(ActivityFileParser.businessDate("activity-2030-01-10.csv")).isEqualTo(D);
        assertThat(ActivityFileParser.businessDate("activity-2030-01-10.csv.part")).isNull();
        assertThat(ActivityFileParser.businessDate("activity-2030-02-30.csv")).isNull();
        assertThat(ActivityFileParser.businessDate("notes.txt")).isNull();
    }
}
