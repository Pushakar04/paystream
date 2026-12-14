package com.paystream.payment.idempotency;

import static org.assertj.core.api.Assertions.assertThat;

import com.paystream.payment.support.AbstractPaymentIT;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Phase 4 contract over HTTP on real MySQL, with no Redis at all (PR 4a): the database primary key
 * alone must keep every mutation exactly-once. Counts are taken from the tables, not from
 * responses.
 */
class IdempotencyApiIT extends AbstractPaymentIT {

    @Autowired MeterRegistry meters;
    @Autowired IdempotencyRecordStore store;
    @Autowired TransactionTemplate tx;

    private double outcome(String o) {
        return meters.counter("paystream.idempotency.requests", "outcome", o).count();
    }

    private Response create(String passport, String key, Object body) {
        return send("POST", "/v1/payments", passport, key, body);
    }

    private int payments(Merchant m) {
        return jdbc.queryForObject(
                "SELECT COUNT(*) FROM payments WHERE merchant_id = ?",
                Integer.class,
                bytes(m.uuid()));
    }

    private int records(Merchant m) {
        return jdbc.queryForObject(
                "SELECT COUNT(*) FROM idempotency_records WHERE merchant_id = ?",
                Integer.class,
                bytes(m.uuid()));
    }

    private static String key() {
        return "k-" + UUID.randomUUID();
    }

    @Test
    void aRetryReplaysTheOriginalResponse() {
        Merchant m = Merchant.random();
        String key = key();

        Response first = create(m.testKey(), key, paymentBody());
        Response retry = create(m.testKey(), key, paymentBody());

        assertThat(first.status()).isEqualTo(201);
        assertThat(first.header("Idempotency-Replayed")).isEqualTo("false");
        assertThat(retry.status()).isEqualTo(201);
        assertThat(retry.header("Idempotency-Replayed")).isEqualTo("true");
        assertThat(retry.raw().body()).isEqualTo(first.raw().body()); // byte-for-byte
        assertThat(retry.header("Location")).isEqualTo(first.header("Location"));
        assertThat(retry.header("Content-Type")).startsWith("application/json");
        assertThat(payments(m)).isOne();
        assertThat(records(m)).isOne();
    }

    @Test
    void formattingAndPropertyOrderDoNotMakeADifferentRequest() {
        Merchant m = Merchant.random();
        String key = key();
        String compact =
                "{\"amount\":5000,\"currency\":\"INR\","
                        + "\"payment_method\":{\"type\":\"card\",\"token\":\"tok_visa\"}}";
        String reordered =
                "{\n"
                        + "  \"payment_method\": { \"token\": \"tok_visa\", \"type\": \"card\" },\n"
                        + "  \"currency\": \"INR\",\n"
                        + "  \"amount\": 5000,\n"
                        + "  \"description\": null\n"
                        + "}";

        assertThat(sendRaw("POST", "/v1/payments", m.testKey(), key, compact).status())
                .isEqualTo(201);
        Response retry = sendRaw("POST", "/v1/payments", m.testKey(), key, reordered);

        assertThat(retry.status()).isEqualTo(201);
        assertThat(retry.header("Idempotency-Replayed")).isEqualTo("true");
        assertThat(payments(m)).isOne();
    }

    @Test
    void theSameKeyForADifferentRequestIs422AndRunsNothing() {
        Merchant m = Merchant.random();
        String key = key();
        String id = create(m.testKey(), key, paymentBody()).body().path("id").asString();

        Response otherAmount = create(m.testKey(), key, with("amount", 999));
        Response otherEndpoint =
                send("POST", "/v1/payments/" + id + "/cancel", m.testKey(), key, null);

        for (Response r : List.of(otherAmount, otherEndpoint)) {
            assertThat(r.status()).isEqualTo(422);
            assertThat(r.code()).isEqualTo("IDEMPOTENCY_KEY_REUSED");
            assertThat(r.body().path("detail").asString()).doesNotContain(key);
        }
        assertThat(payments(m)).isOne();
        assertThat(get("/v1/payments/" + id, m.testKey()).body().path("status").asString())
                .as("the cancel with a reused key did not run")
                .isEqualTo("CREATED");
    }

    @Test
    void aRejectedRequestLeavesNoRecordSoTheKeyCanBeUsedAfterFixingIt() {
        Merchant m = Merchant.random();
        String key = key();

        Response rejected = create(m.testKey(), key, with("currency", "AUD")); // not supported
        assertThat(rejected.status()).isEqualTo(400);
        assertThat(records(m)).isZero();

        Response fixed = create(m.testKey(), key, paymentBody());
        assertThat(fixed.status()).isEqualTo(201);
        assertThat(fixed.header("Idempotency-Replayed")).isEqualTo("false");
    }

    @Test
    void aRetriedCancelReplays200InsteadOfClaimingItFailed() {
        Merchant m = Merchant.random();
        String id = createdPaymentId(m);
        String key = key();
        Map<String, String> body = Map.of("cancellation_reason", "duplicate");
        String path = "/v1/payments/" + id + "/cancel";

        Response first = send("POST", path, m.testKey(), key, body);
        Response retry = send("POST", path, m.testKey(), key, body);
        Response newKey = send("POST", path, m.testKey(), key(), body);

        assertThat(first.status()).isEqualTo(200);
        assertThat(retry.status()).isEqualTo(200);
        assertThat(retry.header("Idempotency-Replayed")).isEqualTo("true");
        assertThat(retry.raw().body()).isEqualTo(first.raw().body());
        // A different key is a different request: the payment really is already cancelled.
        assertThat(newKey.status()).isEqualTo(409);
        assertThat(newKey.code()).isEqualTo("INVALID_STATE_TRANSITION");
        assertThat(cancelledHistoryRows(id)).isOne();
    }

    @Test
    void aReplayShowsWhatTheRequestDidNotTheCurrentState() {
        Merchant m = Merchant.random();
        String key = key();
        String id = create(m.testKey(), key, paymentBody()).body().path("id").asString();
        assertThat(cancel(id, m.testKey(), null).status()).isEqualTo(200);

        Response replay = create(m.testKey(), key, paymentBody());

        assertThat(replay.body().path("status").asString()).isEqualTo("CREATED");
        assertThat(get("/v1/payments/" + id, m.testKey()).body().path("status").asString())
                .isEqualTo("CANCELLED");
    }

    @Test
    void keysAreScopedPerMerchantAndModeAndAreCaseSensitive() {
        Merchant a = Merchant.random();
        Merchant b = Merchant.random();

        Set<String> ids =
                Set.of(
                                create(a.testKey(), "order-1", paymentBody()),
                                create(a.liveKey(), "order-1", paymentBody()),
                                create(b.testKey(), "order-1", paymentBody()),
                                create(a.testKey(), "Order-1", paymentBody()))
                        .stream()
                        .peek(r -> assertThat(r.status()).isEqualTo(201))
                        .peek(r -> assertThat(r.header("Idempotency-Replayed")).isEqualTo("false"))
                        .map(r -> r.body().path("id").asString())
                        .collect(Collectors.toSet());

        assertThat(ids).hasSize(4);
        assertThat(payments(a)).isEqualTo(3);
        assertThat(payments(b)).isOne();
    }

    @Test
    void aCallerWhoMayNotCreateNeverGetsAReplay() {
        Merchant m = Merchant.random();
        String key = key();
        assertThat(create(m.testKey(), key, paymentBody()).status()).isEqualTo(201);

        Response user = create(m.user("OWNER"), key, paymentBody());

        assertThat(user.status()).isEqualTo(403);
        assertThat(user.header("Idempotency-Replayed")).isNull();
    }

    /** Exit criterion 1 without Redis: 50 identical requests at once → exactly one payment. */
    @Test
    void fiftyParallelIdenticalCreatesMakeExactlyOnePayment() throws Exception {
        Merchant m = Merchant.random();
        String passport = m.testKey();
        String key = key();

        double executed = outcome("executed");
        double replayed = outcome("replayed");
        double lostRace = outcome("lost_race");

        List<Response> responses = parallel(50, () -> create(passport, key, paymentBody()));

        // One request did the work; the other 49 either found the record committed before they
        // started (replayed) or ran concurrently and lost the primary-key race (lost_race).
        assertThat(outcome("executed") - executed).isEqualTo(1);
        assertThat((outcome("replayed") - replayed) + (outcome("lost_race") - lostRace))
                .isEqualTo(49);

        assertThat(responses).allSatisfy(r -> assertThat(r.status()).isEqualTo(201));
        assertThat(responses.stream().map(r -> r.body().path("id").asString()).distinct())
                .hasSize(1);
        assertThat(responses.stream().filter(r -> "false".equals(r.header("Idempotency-Replayed"))))
                .hasSize(1);
        assertThat(payments(m)).isOne();
        assertThat(records(m)).isOne();
        assertThat(
                        jdbc.queryForObject(
                                "SELECT COUNT(*) FROM payment_status_history h JOIN payments p"
                                        + " ON p.id = h.payment_id WHERE p.merchant_id = ?",
                                Integer.class,
                                bytes(m.uuid())))
                .as("no orphaned history from rolled-back losers")
                .isOne();
    }

    /**
     * The lost race, made deterministic (the parallel test above hits it only most of the time).
     *
     * <ol>
     *   <li>t0: this test inserts the record for key K and does not commit.
     *   <li>t1: the HTTP request with K finds no record (uncommitted rows are invisible), creates
     *       its payment, then blocks on K's primary key.
     *   <li>t2: this test commits.
     *   <li>t3: the request's insert fails as a duplicate; its transaction, payment included, rolls
     *       back; it looks again and replays what the winner stored.
     * </ol>
     */
    @Test
    void theLoserOfTheInsertRaceRollsBackItsWorkAndReplaysTheWinner() throws Exception {
        Merchant m = Merchant.random();
        String key = key();
        IdempotencyScope scope = new IdempotencyScope(m.uuid(), false, key);
        String fingerprint =
                RequestFingerprint.of("POST", "/v1/payments", JSON.valueToTree(paymentBody()));
        StoredResponse winner =
                new StoredResponse(201, "{\"id\":\"pay_winner\"}", "payment", UUID.randomUUID());
        String passport = m.testKey();
        ExecutorService client = Executors.newSingleThreadExecutor();
        try {
            Future<Response> request =
                    tx.execute(status -> {
                        Instant now = Instant.now();
                        store.insert(
                                scope,
                                new IdempotentCall(key, "POST", "/v1/payments", fingerprint),
                                winner,
                                now,
                                now.plusSeconds(3600));
                        Future<Response> f =
                                client.submit(() -> create(passport, key, paymentBody()));
                        try {
                            f.get(700, TimeUnit.MILLISECONDS);
                            throw new AssertionError("the request should be blocked on the key");
                        } catch (java.util.concurrent.TimeoutException expected) {
                            return f; // blocked, as it should be; commit now
                        } catch (Exception e) {
                            throw new IllegalStateException(e);
                        }
                    });

            Response r = request.get(10, TimeUnit.SECONDS);

            assertThat(r.status()).isEqualTo(201);
            assertThat(r.header("Idempotency-Replayed")).isEqualTo("true");
            assertThat(r.body().path("id").asString()).isEqualTo("pay_winner");
            assertThat(payments(m)).as("the loser's payment was rolled back").isZero();
        } finally {
            client.shutdownNow();
        }
    }

    @Test
    void twentyParallelIdenticalCancelsCancelOnceAndAllSucceed() throws Exception {
        Merchant m = Merchant.random();
        String passport = m.testKey();
        String id = createdPaymentId(m);
        String key = key();

        List<Response> responses =
                parallel(
                        20,
                        () -> send("POST", "/v1/payments/" + id + "/cancel", passport, key, null));

        assertThat(responses).allSatisfy(r -> assertThat(r.status()).isEqualTo(200));
        assertThat(responses.stream().map(Response::body).distinct()).hasSize(1);
        assertThat(cancelledHistoryRows(id)).isOne();
    }

    private int cancelledHistoryRows(String id) {
        return jdbc.queryForObject(
                "SELECT COUNT(*) FROM payment_status_history WHERE payment_id = ?"
                        + " AND to_status = 'CANCELLED'",
                Integer.class,
                bytes(paymentUuid(id)));
    }

    private static List<Response> parallel(int n, Callable<Response> request) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(n);
        try {
            CountDownLatch start = new CountDownLatch(1);
            List<Future<Response>> futures = new ArrayList<>();
            for (int i = 0; i < n; i++) {
                futures.add(
                        pool.submit(() -> {
                            start.await();
                            return request.call();
                        }));
            }
            start.countDown();
            List<Response> responses = new ArrayList<>();
            for (Future<Response> f : futures) {
                responses.add(f.get());
            }
            return responses;
        } finally {
            pool.shutdownNow();
        }
    }
}
