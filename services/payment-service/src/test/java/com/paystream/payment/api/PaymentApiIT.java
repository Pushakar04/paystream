package com.paystream.payment.api;

import static org.assertj.core.api.Assertions.assertThat;

import com.paystream.common.id.IdPrefix;
import com.paystream.common.id.PublicIds;
import com.paystream.payment.support.AbstractPaymentIT;
import com.paystream.test.passport.TestPassports;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** The /v1/payments contract (Phase 3 design §5) and authorization matrix (§2.7). */
class PaymentApiIT extends AbstractPaymentIT {

    // ---- create / get / cancel ----

    @Test
    void createReturnsTheFullPaymentAndLocation() {
        Merchant m = Merchant.random();
        Response r = createPayment(m.testKey(), paymentBody());

        assertThat(r.status()).isEqualTo(201);
        String id = r.body().path("id").asString();
        assertThat(id).startsWith("pay_");
        assertThat(r.header("Location")).isEqualTo("/v1/payments/" + id);
        assertThat(r.body().path("object").asString()).isEqualTo("payment");
        assertThat(r.body().path("status").asString()).isEqualTo("CREATED");
        assertThat(r.body().path("amount").asLong()).isEqualTo(125000);
        assertThat(r.body().path("amount_capturable").asLong()).isZero();
        assertThat(r.body().path("currency").asString()).isEqualTo("INR");
        assertThat(r.body().path("payment_method").path("token").asString())
                .isEqualTo("tok_success");
        assertThat(r.body().path("payment_method").path("last4").isNull()).isTrue();
        assertThat(r.body().path("customer").path("reference").asString()).isEqualTo("cust-551");
        assertThat(r.body().path("metadata").path("channel").asString()).isEqualTo("web");
        assertThat(r.body().path("livemode").asBoolean()).isFalse();
        assertThat(r.body().has("version")).isFalse(); // internals stay internal
        assertThat(r.body().has("merchant_id")).isFalse();
    }

    @Test
    void getReturnsWhatCreateReturned() {
        Merchant m = Merchant.random();
        Response created = createPayment(m.testKey(), paymentBody());
        Response fetched = get("/v1/payments/" + created.body().path("id").asString(), m.testKey());
        assertThat(fetched.status()).isEqualTo(200);
        assertThat(fetched.body()).isEqualTo(created.body()); // incl. microsecond timestamps
    }

    @Test
    void createWritesTheHistoryInTheSameTransaction() {
        Merchant m = Merchant.random();
        String id = createdPaymentId(m);
        Map<String, Object> row =
                jdbc.queryForMap(
                        "SELECT from_status, to_status, actor_type, actor_id"
                                + " FROM payment_status_history WHERE payment_id = ?",
                        bytes(paymentUuid(id)));
        assertThat(row.get("from_status")).isNull();
        assertThat(row.get("to_status")).isEqualTo("CREATED");
        assertThat(row.get("actor_type")).isEqualTo("API_KEY");
        assertThat(row.get("actor_id"))
                .isEqualTo(bytes(PublicIds.decode(IdPrefix.API_KEY, m.testKeyId())));
    }

    @Test
    void cancelOnceThenTheStateMachineSaysNo() {
        Merchant m = Merchant.random();
        String id = createdPaymentId(m);

        Response r = cancel(id, m.testKey(), Map.of("cancellation_reason", "duplicate"));
        assertThat(r.status()).isEqualTo(200);
        assertThat(r.body().path("status").asString()).isEqualTo("CANCELLED");
        assertThat(r.body().path("cancellation_reason").asString()).isEqualTo("duplicate");

        Response again = cancel(id, m.testKey(), null);
        assertThat(again.status()).isEqualTo(409);
        assertThat(again.code()).isEqualTo("INVALID_STATE_TRANSITION");
        assertThat(again.body().path("detail").asString()).contains("CANCELLED");
    }

    @Test
    void cancelWithoutBodyUsesTheDefaultReason() {
        Merchant m = Merchant.random();
        Response r = cancel(createdPaymentId(m), m.testKey(), null);
        assertThat(r.status()).isEqualTo(200);
        assertThat(r.body().path("cancellation_reason").asString())
                .isEqualTo("requested_by_customer");
    }

    @Test
    void cancelRejectsUnknownReasons() {
        Merchant m = Merchant.random();
        Response r =
                cancel(createdPaymentId(m), m.testKey(), Map.of("cancellation_reason", "expired"));
        assertThat(r.status()).isEqualTo(400);
        assertThat(r.code()).isEqualTo("VALIDATION_FAILED");
    }

    @Test
    void liveKeysCreateLivePayments() {
        Merchant m = Merchant.random();
        Response r = createPayment(m.liveKey(), paymentBody());
        assertThat(r.status()).isEqualTo(201);
        assertThat(r.body().path("livemode").asBoolean()).isTrue();
    }

    @Test
    void jpyHasNoMinorUnitAndItsOwnLimit() {
        Merchant m = Merchant.random();
        Map<String, Object> yen = with("currency", "JPY");
        yen.put("amount", 1_000_000);
        assertThat(createPayment(m.testKey(), yen).status()).isEqualTo(201);
        yen.put("amount", 1_000_001);
        assertThat(createPayment(m.testKey(), yen).code()).isEqualTo("VALIDATION_FAILED");
    }

    // ---- validation ----

    @Test
    void validationMatrix() {
        Merchant m = Merchant.random();
        List<Map<String, Object>> invalid =
                List.of(
                        with("amount", 0),
                        with("amount", -5),
                        with("amount", 10_000_001), // > INR max (₹100,000.00)
                        with("currency", "inr"),
                        with("currency", "XYZ"), // well-formed, unknown
                        with("currency", "CHF"), // real currency, not enabled
                        with("payment_method", Map.of("type", "upi", "token", "tok_x")),
                        with("payment_method", Map.of("type", "card", "token", "pm_123")),
                        with("payment_method", Map.of("type", "card")),
                        with("capture_method", "LATER"),
                        with("merchant_reference", "x".repeat(65)),
                        with("description", "x".repeat(256)),
                        with("customer", Map.of("reference", "x".repeat(65))),
                        with("metadata", Map.of("k".repeat(41), "v")),
                        with("metadata", Map.of("k", "v".repeat(501))),
                        with("metadata", manyKeys(21)));
        for (Map<String, Object> body : invalid) {
            Response r = createPayment(m.testKey(), body);
            assertThat(r.status()).as(body.toString()).isEqualTo(400);
            assertThat(r.code()).as(body.toString()).isEqualTo("VALIDATION_FAILED");
        }
        Map<String, Object> noAmount = paymentBody();
        noAmount.remove("amount");
        assertThat(createPayment(m.testKey(), noAmount).code()).isEqualTo("VALIDATION_FAILED");
    }

    @Test
    void cardNumbersAreRejectedAndNeverEchoed() {
        Merchant m = Merchant.random();
        for (String token :
                List.of("4242424242424242", "tok_4242424242424242", "tok_x4111111111111111y")) {
            Response r =
                    createPayment(
                            m.testKey(),
                            with("payment_method", Map.of("type", "card", "token", token)));
            assertThat(r.status()).as(token).isEqualTo(400);
            assertThat(r.raw().body()).doesNotContain("4242424242424242").doesNotContain("4111");
        }
    }

    @Test
    void strictJsonForMoney() {
        Merchant m = Merchant.random();
        // 12.5 must not be truncated to 12, and "125000" must not be guessed into a number
        for (String amount : List.of("12.5", "\"125000\"", "1e3")) {
            String raw =
                    JSON.writeValueAsString(paymentBody())
                            .replace("\"amount\":125000", "\"amount\":" + amount);
            Response r = sendRaw("POST", "/v1/payments", m.testKey(), "idem-strict", raw);
            assertThat(r.status()).as(amount).isEqualTo(400);
            assertThat(r.body().path("errors").get(0).path("field").asString())
                    .as(amount)
                    .isEqualTo("amount");
        }
    }

    @Test
    void unknownFieldsAreRejectedNotIgnored() {
        Merchant m = Merchant.random();
        Response r = createPayment(m.testKey(), with("statement_descriptor", "SHOES")); // not yet
        assertThat(r.status()).isEqualTo(400);
        assertThat(r.body().path("errors").get(0).path("field").asString())
                .isEqualTo("statement_descriptor");
    }

    @Test
    void bodiesOver16KbAre413() {
        Merchant m = Merchant.random();
        Response r = createPayment(m.testKey(), with("description", "x".repeat(17_000)));
        assertThat(r.status()).isEqualTo(413);
        assertThat(r.code()).isEqualTo("PAYLOAD_TOO_LARGE");
    }

    @Test
    void malformedIdsAre400() {
        Merchant m = Merchant.random();
        assertThat(get("/v1/payments/nope", m.testKey()).code()).isEqualTo("VALIDATION_FAILED");
        String refundId = PublicIds.newId(IdPrefix.REFUND);
        assertThat(get("/v1/payments/" + refundId, m.testKey()).status()).isEqualTo(400);
    }

    // ---- Idempotency-Key header (validated in Phase 3, enforced in Phase 4) ----

    @Test
    void idempotencyKeyIsRequiredAndValidated() {
        Merchant m = Merchant.random();
        Response missing = send("POST", "/v1/payments", m.testKey(), null, paymentBody());
        assertThat(missing.status()).isEqualTo(400);
        assertThat(missing.code()).isEqualTo("IDEMPOTENCY_KEY_MISSING");

        for (String bad : List.of("has space", "x".repeat(65), "semi;colon")) {
            Response r = send("POST", "/v1/payments", m.testKey(), bad, paymentBody());
            assertThat(r.code()).as(bad).isEqualTo("IDEMPOTENCY_KEY_INVALID");
        }
        String id = createdPaymentId(m);
        Response cancelWithout =
                send("POST", "/v1/payments/" + id + "/cancel", m.testKey(), null, null);
        assertThat(cancelWithout.code()).isEqualTo("IDEMPOTENCY_KEY_MISSING");
    }

    // ---- authorization matrix (§2.7) ----

    @Test
    void otherMerchantsPaymentsAreNotFound() {
        Merchant owner = Merchant.random();
        Merchant other = Merchant.random();
        String id = createdPaymentId(owner);
        assertThat(get("/v1/payments/" + id, other.testKey()).status()).isEqualTo(404);
        assertThat(get("/v1/payments/" + id, other.user("OWNER")).status()).isEqualTo(404);
        assertThat(cancel(id, other.testKey(), null).status()).isEqualTo(404);
        assertThat(get("/v1/payments/" + id, owner.testKey()).body().path("status").asString())
                .isEqualTo("CREATED"); // untouched
    }

    @Test
    void keysOnlySeeTheirModeUsersSeeBoth() {
        Merchant m = Merchant.random();
        String testPayment = createdPaymentId(m);
        Response live = get("/v1/payments/" + testPayment, m.liveKey());
        assertThat(live.status()).isEqualTo(403);
        assertThat(live.code()).isEqualTo("MODE_MISMATCH");
        assertThat(cancel(testPayment, m.liveKey(), null).code()).isEqualTo("MODE_MISMATCH");
        assertThat(get("/v1/payments/" + testPayment, m.user("VIEWER")).status()).isEqualTo(200);
    }

    @Test
    void usersReadButDoNotCreateOrCancel() {
        Merchant m = Merchant.random();
        Response create = createPayment(m.user("OWNER"), paymentBody());
        assertThat(create.status()).isEqualTo(403);
        assertThat(create.code()).isEqualTo("FORBIDDEN");
        assertThat(cancel(createdPaymentId(m), m.user("OWNER"), null).status()).isEqualTo(403);
    }

    @Test
    void anonymousServiceAndMissingPassportsAreRefused() {
        Merchant m = Merchant.random();
        String id = createdPaymentId(m);
        assertThat(get("/v1/payments/" + id, null).status()).isEqualTo(401);
        assertThat(get("/v1/payments/" + id, TestPassports.anonymous("203.0.113.7")).status())
                .isEqualTo(403);
        assertThat(get("/v1/payments/" + id, TestPassports.service()).status()).isEqualTo(403);
    }

    // ---- helpers ----

    private static Map<String, String> manyKeys(int n) {
        Map<String, String> map = new HashMap<>();
        for (int i = 0; i < n; i++) {
            map.put("k" + i, "v");
        }
        return map;
    }
}
