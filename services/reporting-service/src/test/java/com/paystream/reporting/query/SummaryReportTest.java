package com.paystream.reporting.query;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

import com.paystream.common.error.ErrorCode;
import com.paystream.common.error.PaystreamException;
import com.paystream.reporting.ReportingProperties;
import com.paystream.reporting.messaging.ReportingTopics;
import com.paystream.reporting.query.StatsStore.Bucket;
import com.paystream.reporting.query.SummaryReport.Day;
import com.paystream.reporting.query.SummaryReport.Series;
import com.paystream.security.Caller;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class SummaryReportTest {

    static final ZoneId IST = ZoneId.of("Asia/Kolkata");
    static final LocalDate DEC_1 = LocalDate.of(2026, 12, 1);

    @Test
    void bucketsAddUpIntoLocalDaysPerCurrency() {
        List<Series> series =
                SummaryReport.series(
                        List.of(
                                bucket(
                                        "INR",
                                        "2026-11-30T18:30:00Z",
                                        1,
                                        1,
                                        0,
                                        0,
                                        1,
                                        1_000,
                                        0,
                                        0,
                                        20),
                                bucket(
                                        "INR",
                                        "2026-12-01T18:15:00Z",
                                        2,
                                        1,
                                        1,
                                        1,
                                        1,
                                        3_000,
                                        1,
                                        500,
                                        60),
                                bucket("INR", "2026-12-01T18:30:00Z", 1, 0, 0, 0, 0, 0, 0, 0, 0),
                                bucket("USD", "2026-12-01T00:00:00Z", 1, 0, 0, 0, 0, 0, 0, 0, 0)),
                        DEC_1,
                        DEC_1.plusDays(1),
                        IST);

        assertThat(series).extracting(Series::currency).containsExactly("INR", "USD");
        Day dec1 = series.get(0).days().get(0);
        assertThat(dec1.date()).isEqualTo(DEC_1);
        assertThat(dec1.paymentsCreated()).isEqualTo(3);
        assertThat(dec1.authorizationsSucceeded()).isEqualTo(2);
        assertThat(dec1.authorizationsFailed()).isEqualTo(2); // declined + failed
        assertThat(dec1.authorizationSuccessRate()).isEqualTo(0.5);
        assertThat(dec1.capturedAmount()).isEqualTo(4_000);
        assertThat(dec1.refundedAmount()).isEqualTo(500);
        assertThat(dec1.feeAmount()).isEqualTo(80);
        assertThat(dec1.netAmount()).isEqualTo(4_000 - 500 - 80);

        Day dec2 = series.get(0).days().get(1);
        assertThat(dec2.paymentsCreated()).isEqualTo(1);
        assertThat(dec2.authorizationSuccessRate()).isNull();
        assertThat(series.get(1).days()).hasSize(2); // every day for every currency
    }

    @Test
    void theRateIsRoundedToFourPlaces() {
        Day d =
                SummaryReport.series(
                                List.of(
                                        bucket(
                                                "INR",
                                                "2026-12-01T00:00:00Z",
                                                0,
                                                110,
                                                5,
                                                3,
                                                0,
                                                0,
                                                0,
                                                0,
                                                0)),
                                DEC_1,
                                DEC_1,
                                ZoneId.of("UTC"))
                        .getFirst()
                        .days()
                        .getFirst();
        assertThat(d.authorizationSuccessRate()).isEqualTo(0.9322); // 110 / 118
    }

    @Test
    void noBucketsNoSeries() {
        assertThat(SummaryReport.series(List.of(), DEC_1, DEC_1, IST)).isEmpty();
    }

    @Test
    void refusalsHappenBeforeAnyQuery() {
        StatsStore store = mock(StatsStore.class);
        SummaryReport report =
                new SummaryReport(
                        store,
                        new ReportingProperties(
                                new ReportingProperties.Consumer(
                                        true,
                                        1,
                                        Duration.ofMillis(1),
                                        Duration.ofMillis(1),
                                        ReportingTopics.GROUP),
                                new ReportingProperties.PaymentList(100),
                                new ReportingProperties.Summary(7)));
        Caller service = new Caller(Caller.Type.SERVICE, UUID.randomUUID(), null, null, null, null);
        assertThatThrownBy(() ->
                        report.summary(
                                service,
                                new SummaryReport.Request(
                                        "2026-12-01", "2026-12-01", null, null, null)))
                .isInstanceOfSatisfying(
                        PaystreamException.class,
                        e -> assertThat(e.errorCode()).isEqualTo(ErrorCode.FORBIDDEN));
        verifyNoInteractions(store);
    }

    private static Bucket bucket(
            String currency,
            String start,
            long created,
            long authorized,
            long declined,
            long failed,
            long captured,
            long capturedAmount,
            long refunded,
            long refundedAmount,
            long fee) {
        return new Bucket(
                currency,
                Instant.parse(start),
                created,
                authorized,
                declined,
                failed,
                captured,
                capturedAmount,
                refunded,
                refundedAmount,
                fee);
    }
}
