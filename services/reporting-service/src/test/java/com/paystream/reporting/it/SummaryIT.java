package com.paystream.reporting.it;

import static org.assertj.core.api.Assertions.assertThat;

import com.paystream.common.id.IdPrefix;
import com.paystream.common.id.PublicIds;
import com.paystream.events.EventEnvelope;
import com.paystream.events.payment.CaptureMethod;
import com.paystream.reporting.support.AbstractReportingIT;
import com.paystream.reporting.support.TestPayment;
import com.paystream.test.passport.TestPassports;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/** {@code GET /v1/reports/summary} over the real buckets (phase-12 §5.1, F12-g). */
class SummaryIT extends AbstractReportingIT {

    final String merchant = PublicIds.newId(IdPrefix.MERCHANT);
    final String key = TestPassports.apiKey(merchant, PublicIds.newId(IdPrefix.API_KEY), "test");

    /**
     * F12-g: an IST merchant. 18:20 UTC on 1 Dec is 23:50 IST, still 1 Dec; 18:40 UTC is 00:10 IST
     * on 2 Dec. The same data read in UTC puts both on 1 Dec.
     */
    @Test
    void daysFollowTheMerchantsTimeZone() {
        TestPayment beforeMidnight = payment("2026-12-01T18:20:00Z", "INR");
        TestPayment afterMidnight = payment("2026-12-01T18:40:00Z", "INR");
        TestPayment declined = payment("2026-12-01T18:41:00Z", "INR");
        TestPayment usd = payment("2026-12-01T18:42:00Z", "USD");
        List<EventEnvelope> events = new ArrayList<>(beforeMidnight.capturedWithRefunds(100));
        events.addAll(afterMidnight.capturedWithRefunds(150, 2_000));
        events.add(declined.created(CaptureMethod.AUTOMATIC));
        events.add(declined.authorizationPending(CaptureMethod.AUTOMATIC));
        events.add(declined.declined());
        events.addAll(usd.capturedWithRefunds(30));
        publish(events);
        await(
                "all projected",
                () ->
                        sum("SELECT COALESCE(SUM(refunded_amount), 0) FROM merchant_stats_15m")
                                        == 2_000
                                && sum(
                                                "SELECT COALESCE(SUM(fee_amount), 0) FROM"
                                                        + " merchant_stats_15m")
                                        == 280
                                && sum(
                                                "SELECT COALESCE(SUM(declined_count), 0) FROM"
                                                        + " merchant_stats_15m")
                                        == 1);

        JsonNode ist =
                ok("/v1/reports/summary?from=2026-12-01&to=2026-12-03&timezone=Asia/Kolkata");
        assertThat(ist.path("object").asString()).isEqualTo("report.summary");
        assertThat(ist.path("timezone").asString()).isEqualTo("Asia/Kolkata");
        assertThat(ist.path("granularity").asString()).isEqualTo("day");
        assertThat(ist.path("series")).hasSize(2);
        JsonNode inr = ist.path("series").get(0);
        assertThat(inr.path("currency").asString()).isEqualTo("INR");
        assertThat(inr.path("days")).hasSize(3); // every day, even the empty one

        JsonNode dec1 = inr.path("days").get(0);
        assertThat(dec1.path("date").asString()).isEqualTo("2026-12-01");
        assertThat(dec1.path("payments_created").asLong()).isEqualTo(1);
        assertThat(dec1.path("captured_amount").asLong()).isEqualTo(5_000);
        assertThat(dec1.path("authorization_success_rate").asDouble()).isEqualTo(1.0);
        assertThat(dec1.path("net_amount").asLong()).isEqualTo(4_900);

        JsonNode dec2 = inr.path("days").get(1);
        assertThat(dec2.path("date").asString()).isEqualTo("2026-12-02");
        assertThat(dec2.path("payments_created").asLong()).isEqualTo(2);
        assertThat(dec2.path("authorizations_succeeded").asLong()).isEqualTo(1);
        assertThat(dec2.path("authorizations_failed").asLong()).isEqualTo(1);
        assertThat(dec2.path("authorization_success_rate").asDouble()).isEqualTo(0.5);
        assertThat(dec2.path("captured_count").asLong()).isEqualTo(1);
        assertThat(dec2.path("refunded_count").asLong()).isEqualTo(1);
        assertThat(dec2.path("refunded_amount").asLong()).isEqualTo(2_000);
        assertThat(dec2.path("fee_amount").asLong()).isEqualTo(150);
        assertThat(dec2.path("net_amount").asLong()).isEqualTo(5_000 - 2_000 - 150);

        JsonNode dec3 = inr.path("days").get(2);
        assertThat(dec3.path("payments_created").asLong()).isZero();
        assertThat(dec3.path("authorization_success_rate").isNull()).isTrue(); // no data ≠ 0

        JsonNode usdDays = ist.path("series").get(1);
        assertThat(usdDays.path("currency").asString()).isEqualTo("USD");
        assertThat(usdDays.path("days").get(1).path("captured_amount").asLong()).isEqualTo(5_000);

        JsonNode utc = ok("/v1/reports/summary?from=2026-12-01&to=2026-12-01");
        assertThat(utc.path("timezone").asString()).isEqualTo("UTC");
        JsonNode utcInr = utc.path("series").get(0).path("days");
        assertThat(utcInr).hasSize(1);
        assertThat(utcInr.get(0).path("payments_created").asLong()).isEqualTo(3);

        // Another merchant sees nothing; nor does the live mode of this one.
        String theirs =
                TestPassports.apiKey(
                        PublicIds.newId(IdPrefix.MERCHANT),
                        PublicIds.newId(IdPrefix.API_KEY),
                        "test");
        assertThat(
                        get("/v1/reports/summary?from=2026-12-01&to=2026-12-03", theirs)
                                .body()
                                .path("series"))
                .isEmpty();
        String live = TestPassports.apiKey(merchant, PublicIds.newId(IdPrefix.API_KEY), "live");
        assertThat(
                        get("/v1/reports/summary?from=2026-12-01&to=2026-12-03", live)
                                .body()
                                .path("series"))
                .isEmpty();
    }

    @Test
    void badRangesAndZonesAreRefused() {
        for (String bad :
                List.of(
                        "to=2026-12-01",
                        "from=2026-12-01",
                        "from=2026-12-02&to=2026-12-01",
                        "from=2026-01-01&to=2026-04-04", // 94 days
                        "from=2026-12-01&to=2026-12-01&timezone=Mars/Olympus",
                        "from=2026-12-01&to=2026-12-01&granularity=week",
                        "from=1969-12-31&to=1970-01-01",
                        "from=01-12-2026&to=2026-12-02",
                        // Liberia used UTC-00:44:30 until 1972: days don't align with buckets.
                        "from=1971-01-01&to=1971-01-02&timezone=Africa/Monrovia")) {
            Response r = get("/v1/reports/summary?" + bad, key);
            assertThat(r.status()).as(bad).isEqualTo(400);
            assertThat(r.code()).as(bad).isEqualTo("VALIDATION_FAILED");
        }
        assertThat(get("/v1/reports/summary?from=2026-01-01&to=2026-04-03", key).status())
                .isEqualTo(200); // exactly 93 days
        assertThat(
                        get(
                                        "/v1/reports/summary?from=2026-12-01&to=2026-12-01&timezone="
                                            + "Asia/Kathmandu",
                                        key)
                                .status())
                .isEqualTo(200); // +05:45 is a whole number of quarter hours
        assertThat(get("/v1/reports/summary?from=2026-12-01&to=2026-12-01", null).status())
                .isEqualTo(401);
        assertThat(
                        get(
                                        "/v1/reports/summary?from=2026-12-01&to=2026-12-01",
                                        TestPassports.anonymous("203.0.113.9"))
                                .status())
                .isEqualTo(403);
    }

    private TestPayment payment(String start, String currency) {
        return new TestPayment(merchant, 5_000, currency, false, Instant.parse(start));
    }

    private JsonNode ok(String path) {
        Response r = get(path, key);
        assertThat(r.status()).as(path).isEqualTo(200);
        return r.body();
    }
}
