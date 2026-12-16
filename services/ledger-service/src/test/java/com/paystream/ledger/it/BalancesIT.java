package com.paystream.ledger.it;

import static org.assertj.core.api.Assertions.assertThat;

import com.paystream.common.id.IdPrefix;
import com.paystream.common.id.PublicIds;
import com.paystream.ledger.support.AbstractLedgerIT;
import com.paystream.test.passport.TestPassports;
import org.junit.jupiter.api.Test;

/** {@code GET /v1/balances} (design §5.1): captures in over Kafka, balances out over HTTP. */
class BalancesIT extends AbstractLedgerIT {

    private final String merchant = PublicIds.newId(IdPrefix.MERCHANT);
    private final String testKey =
            TestPassports.apiKey(merchant, PublicIds.newId(IdPrefix.API_KEY), "test");

    @Test
    void capturesShowUpAsWhatThePlatformOwesPerCurrency() {
        publish(captured(merchant, PublicIds.newId(IdPrefix.PAYMENT), 125_000));
        publish(captured(merchant, PublicIds.newId(IdPrefix.PAYMENT), 100_000));
        publish(captured(merchant, PublicIds.newId(IdPrefix.PAYMENT), 10_000, "USD"));

        // Eventually consistent: the balance moves once the ledger has consumed the captures.
        await("both currencies booked", () -> balanceBody().contains("USD") && inr() == 220_500);

        Response r = get("/v1/balances", testKey);
        assertThat(r.status()).isEqualTo(200);
        assertThat(r.body().path("object").asString()).isEqualTo("balance");
        assertThat(r.body().path("livemode").asBoolean()).isFalse();
        assertThat(r.body().path("payable").toString())
                .isEqualTo(
                        "[{\"currency\":\"INR\",\"amount\":220500},"
                                + "{\"currency\":\"USD\",\"amount\":9800}]");
    }

    @Test
    void aMerchantWithNoPostingsHasAnEmptyList() {
        Response r = get("/v1/balances", testKey);

        assertThat(r.status()).isEqualTo(200);
        assertThat(r.body().path("payable").isArray()).isTrue();
        assertThat(r.body().path("payable").size()).isZero();
    }

    @Test
    void theKeysModeDecidesWhichBooksAreReadAndOthersCantSeeThem() {
        publish(captured(merchant, PublicIds.newId(IdPrefix.PAYMENT), 50_000));
        await("booked", () -> inr() == 49_000);

        String liveKey = TestPassports.apiKey(merchant, PublicIds.newId(IdPrefix.API_KEY), "live");
        Response live = get("/v1/balances", liveKey);
        assertThat(live.body().path("livemode").asBoolean()).isTrue();
        assertThat(live.body().path("payable").size()).isZero(); // test money is not real money

        String other = PublicIds.newId(IdPrefix.MERCHANT);
        Response theirs =
                get(
                        "/v1/balances",
                        TestPassports.apiKey(other, PublicIds.newId(IdPrefix.API_KEY), "test"));
        assertThat(theirs.body().path("payable").size()).isZero();
    }

    @Test
    void onlyApiKeysMayReadBalances() {
        Response user =
                get(
                        "/v1/balances",
                        TestPassports.user(
                                merchant, PublicIds.newId(IdPrefix.MERCHANT_USER), "OWNER"));
        assertThat(user.status()).isEqualTo(403);
        assertThat(user.body().path("type").asString()).isNotBlank(); // RFC 9457 problem

        assertThat(get("/v1/balances", null).status()).isEqualTo(401);
        assertThat(get("/v1/balances", TestPassports.anonymous("203.0.113.9")).status())
                .isEqualTo(403);
    }

    private String balanceBody() {
        return get("/v1/balances", testKey).body().toString();
    }

    private long inr() {
        for (var p : get("/v1/balances", testKey).body().path("payable")) {
            if (p.path("currency").asString().equals("INR")) {
                return p.path("amount").asLong();
            }
        }
        return 0;
    }
}
