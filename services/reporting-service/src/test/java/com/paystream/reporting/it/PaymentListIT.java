package com.paystream.reporting.it;

import static org.assertj.core.api.Assertions.assertThat;

import com.paystream.common.id.IdPrefix;
import com.paystream.common.id.PublicIds;
import com.paystream.events.EventEnvelope;
import com.paystream.events.payment.CaptureMethod;
import com.paystream.reporting.query.PaymentListStore;
import com.paystream.reporting.query.PaymentListStore.Criteria;
import com.paystream.reporting.query.PaymentListStore.Cursor;
import com.paystream.reporting.support.AbstractReportingIT;
import com.paystream.reporting.support.TestPayment;
import com.paystream.test.passport.TestPassports;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/** {@code GET /v1/payments} against the real read model (phase-12 §5.1, F12-f). */
class PaymentListIT extends AbstractReportingIT {

    static final Instant T0 = Instant.parse("2026-12-01T10:00:00Z");

    final String merchant = PublicIds.newId(IdPrefix.MERCHANT);
    final String testKey =
            TestPassports.apiKey(merchant, PublicIds.newId(IdPrefix.API_KEY), "test");

    /**
     * F12-f: 250 payments, 5 per second (ties on created_at), read in pages of 20 while new
     * payments keep arriving, both newer than everything and older than the page being read. Every
     * original payment is returned exactly once, newest first.
     */
    @Test
    void pagesHaveNoGapsAndNoDuplicatesWhilePaymentsArrive() {
        Set<String> original = new LinkedHashSet<>();
        List<EventEnvelope> events = new ArrayList<>();
        for (int i = 0; i < 250; i++) {
            TestPayment p = payment(T0.plusSeconds(i / 5), "INR", false);
            original.add(p.payment);
            events.add(p.created(CaptureMethod.AUTOMATIC));
        }
        publish(events);
        await("250 listed", () -> listed() == 250);

        List<String> seen = new ArrayList<>();
        List<Instant> order = new ArrayList<>();
        String after = null;
        int pages = 0;
        int arrived = 0;
        while (true) {
            JsonNode page =
                    get(
                                    "/v1/payments?limit=20"
                                            + (after == null ? "" : "&starting_after=" + after),
                                    testKey)
                            .body();
            for (JsonNode p : page.path("data")) {
                seen.add(p.path("id").asString());
                order.add(Instant.parse(p.path("created_at").asString()));
            }
            pages++;
            if (!page.path("has_more").asBoolean()) {
                break;
            }
            after = seen.getLast();
            // Between pages: one payment newer than all, one in the middle of the range.
            publish(
                    payment(T0.plusSeconds(3_600 + pages), "INR", false)
                            .created(CaptureMethod.AUTOMATIC));
            publish(payment(T0.plusSeconds(25), "INR", false).created(CaptureMethod.AUTOMATIC));
            arrived += 2;
            int expected = 250 + arrived;
            await("arrivals listed", () -> listed() == expected);
        }

        assertThat(new HashSet<>(seen)).hasSameSizeAs(seen); // no duplicates
        assertThat(seen).containsAll(original); // no gaps
        assertThat(order).isSortedAccordingTo((a, b) -> b.compareTo(a)); // newest first
        assertThat(pages).isGreaterThanOrEqualTo(13);
    }

    /** The plan behind the list: the index, read in order, no filesort (F12-f). */
    @Test
    void theListReadsTheIndexInOrderWithoutAFilesort() {
        List<EventEnvelope> events = new ArrayList<>();
        for (int i = 0; i < 200; i++) {
            TestPayment p = payment(T0.plusSeconds(i), "INR", false);
            events.add(p.created(CaptureMethod.AUTOMATIC));
            if (i % 2 == 0) {
                events.add(p.authorizationPending(CaptureMethod.AUTOMATIC));
            }
        }
        // Another merchant's rows, so the merchant prefix actually narrows something.
        for (int i = 0; i < 100; i++) {
            events.add(new TestPayment(1_000, T0.plusSeconds(i)).created(CaptureMethod.AUTOMATIC));
        }
        publish(events);
        await("300 listed", () -> count("SELECT COUNT(*) FROM payment_read_model") == 300);
        jdbc.execute("ANALYZE TABLE payment_read_model");

        UUID m = PublicIds.decode(IdPrefix.MERCHANT, merchant);
        Cursor cursor = new Cursor(T0.plusSeconds(150), UUID.randomUUID());
        assertPlan(new Criteria(m, false, null, null, null, null, null, 21), "idx_prm_list");
        assertPlan(new Criteria(m, false, null, null, null, null, cursor, 21), "idx_prm_list");
        assertPlan(
                new Criteria(m, false, null, "INR", T0, T0.plusSeconds(100), cursor, 21),
                "idx_prm_list");
        assertPlan(
                new Criteria(m, false, "AUTHORIZATION_PENDING", null, null, null, cursor, 21),
                "idx_prm_status");
    }

    private void assertPlan(Criteria criteria, String index) {
        List<Object> args = new ArrayList<>();
        String sql = PaymentListStore.sql(criteria, args);
        List<Map<String, Object>> plan = jdbc.queryForList("EXPLAIN " + sql, args.toArray());
        assertThat(plan).as(sql + " " + plan).hasSize(1);
        assertThat(plan.getFirst().get("key")).as(sql + " " + plan).isEqualTo(index);
        assertThat(String.valueOf(plan.getFirst().get("Extra"))).as(sql).doesNotContain("filesort");
    }

    @Test
    void filtersNarrowTheListAndOnlyTheCallersPaymentsInTheirModeAppear() {
        TestPayment captured = payment(T0, "INR", false);
        TestPayment usd = payment(T0.plusSeconds(10), "USD", false);
        TestPayment live = payment(T0.plusSeconds(20), "INR", true);
        TestPayment later = payment(T0.plusSeconds(3_600), "INR", false);
        TestPayment theirs = new TestPayment(1_000, T0);
        List<EventEnvelope> events = new ArrayList<>(captured.capturedWithRefunds(100, 1_000));
        events.add(usd.created(CaptureMethod.AUTOMATIC));
        events.add(live.created(CaptureMethod.AUTOMATIC));
        events.add(later.created(CaptureMethod.AUTOMATIC));
        events.add(theirs.created(CaptureMethod.AUTOMATIC));
        // A stub: only a ledger event so far. Not listed until payment.created arrives.
        TestPayment stub = payment(T0.plusSeconds(30), "INR", false);
        stub.created(CaptureMethod.AUTOMATIC); // its payment events: not published (yet)
        stub.authorizationPending(CaptureMethod.AUTOMATIC);
        stub.authorized(CaptureMethod.AUTOMATIC);
        stub.capturePending();
        stub.captured();
        events.add(stub.ledgerCapture(10));
        publish(events);
        await(
                "all projected",
                () ->
                        row(captured.payment) != null
                                && row(captured.payment).amountRefunded() == 1_000
                                && row(captured.payment).feeAmount() == 100
                                && row(theirs.payment) != null
                                && row(stub.payment) != null
                                && row(later.payment) != null
                                && row(usd.payment) != null
                                && row(live.payment) != null);

        assertThat(ids("/v1/payments", testKey))
                .containsExactly(later.payment, usd.payment, captured.payment);
        assertThat(ids("/v1/payments?status=PARTIALLY_REFUNDED", testKey))
                .containsExactly(captured.payment);
        assertThat(ids("/v1/payments?currency=USD", testKey)).containsExactly(usd.payment);
        assertThat(
                        ids(
                                "/v1/payments?created_gte=2026-12-01T10:00:05Z"
                                        + "&created_lt=2026-12-01T11:00:01Z",
                                testKey))
                .containsExactly(usd.payment);
        assertThat(ids("/v1/payments?created_lt=2026-12-01T10:00:01Z", testKey)).isEmpty();
        assertThat(ids("/v1/payments?created_lt=2026-12-01T10:00:01.000001Z", testKey))
                .containsExactly(captured.payment);

        JsonNode p =
                get("/v1/payments?currency=INR&limit=1&starting_after=" + later.payment, testKey)
                        .body();
        assertThat(p.path("object").asString()).isEqualTo("list");
        assertThat(p.path("has_more").asBoolean()).isFalse();
        JsonNode one = p.path("data").get(0);
        assertThat(one.path("id").asString()).isEqualTo(captured.payment);
        assertThat(one.path("object").asString()).isEqualTo("payment");
        assertThat(one.path("livemode").asBoolean()).isFalse();
        assertThat(one.path("status").asString()).isEqualTo("PARTIALLY_REFUNDED");
        assertThat(one.path("amount").asLong()).isEqualTo(5_000);
        assertThat(one.path("amount_captured").asLong()).isEqualTo(5_000);
        assertThat(one.path("amount_refunded").asLong()).isEqualTo(1_000);
        assertThat(one.path("fee").asLong()).isEqualTo(100);
        assertThat(one.path("net").asLong()).isEqualTo(5_000 - 100 - 1_000);
        assertThat(one.path("created_at").asString()).isEqualTo("2026-12-01T10:00:01Z");

        String liveKey = TestPassports.apiKey(merchant, PublicIds.newId(IdPrefix.API_KEY), "live");
        assertThat(ids("/v1/payments", liveKey)).containsExactly(live.payment);
        String user =
                TestPassports.user(merchant, PublicIds.newId(IdPrefix.MERCHANT_USER), "VIEWER");
        assertThat(ids("/v1/payments", user)).hasSize(3); // a user: test mode unless asked
        assertThat(ids("/v1/payments?livemode=true", user)).containsExactly(live.payment);

        // Another merchant's payment, or another mode's, is no cursor: 400, not a leak.
        assertThat(get("/v1/payments?starting_after=" + theirs.payment, testKey).code())
                .isEqualTo("VALIDATION_FAILED");
        assertThat(get("/v1/payments?starting_after=" + live.payment, testKey).status())
                .isEqualTo(400);
        assertThat(get("/v1/payments?starting_after=" + stub.payment, testKey).status())
                .isEqualTo(400);
    }

    @Test
    void whoMayListAndWhatIsRefused() {
        assertThat(get("/v1/payments", null).status()).isEqualTo(401);
        assertThat(get("/v1/payments", TestPassports.anonymous("203.0.113.9")).status())
                .isEqualTo(403);
        Response mismatch = get("/v1/payments?livemode=true", testKey);
        assertThat(mismatch.status()).isEqualTo(403);
        assertThat(mismatch.code()).isEqualTo("MODE_MISMATCH");

        for (String bad :
                List.of(
                        "limit=0",
                        "limit=101",
                        "limit=ten",
                        "status=captured",
                        "status=UNKNOWN",
                        "currency=inr",
                        "created_gte=2026-12-01",
                        "created_gte=2026-12-02T00:00:00Z&created_lt=2026-12-01T00:00:00Z",
                        "starting_after=re_notapayment",
                        "livemode=yes")) {
            Response r = get("/v1/payments?" + bad, testKey);
            assertThat(r.status()).as(bad).isEqualTo(400);
            assertThat(r.code()).as(bad).isEqualTo("VALIDATION_FAILED");
        }
        assertThat(get("/v1/payments?limit=100", testKey).status()).isEqualTo(200);
    }

    private TestPayment payment(Instant start, String currency, boolean livemode) {
        return new TestPayment(merchant, 5_000, currency, livemode, start);
    }

    private int listed() {
        return count(
                "SELECT COUNT(*) FROM payment_read_model WHERE created_at IS NOT NULL"
                        + " AND merchant_id = ?",
                com.paystream.reporting.infrastructure.Binary.bytes(
                        PublicIds.decode(IdPrefix.MERCHANT, merchant)));
    }

    private List<String> ids(String path, String passport) {
        Response r = get(path, passport);
        assertThat(r.status()).as(path).isEqualTo(200);
        List<String> ids = new ArrayList<>();
        r.body().path("data").forEach(p -> ids.add(p.path("id").asString()));
        return ids;
    }
}
