package com.paystream.payment.idempotency;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.paystream.payment.support.AbstractPaymentIT;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.transaction.support.TransactionTemplate;

/** The table and its store on real MySQL: the guarantee itself, CHECKs and key collation. */
class IdempotencyRecordStoreIT extends AbstractPaymentIT {

    @Autowired IdempotencyRecordStore store;
    @Autowired TransactionTemplate tx;

    private static final Instant NOW = Instant.now().truncatedTo(ChronoUnit.MICROS);
    private static final String FP = "0".repeat(64);

    private static StoredResponse response() {
        return new StoredResponse(
                201, "{\"id\":\"pay_x\",\"amount\":100}", "payment", UUID.randomUUID());
    }

    private void insert(IdempotencyScope scope, StoredResponse r) {
        tx.executeWithoutResult(s ->
                store.insert(
                        scope,
                        new IdempotentCall(scope.key(), "POST", "/v1/payments", FP),
                        r,
                        NOW,
                        NOW.plusSeconds(60)));
    }

    @Test
    void roundTripsAndRefusesASecondCommitForTheSameScope() {
        IdempotencyScope scope = new IdempotencyScope(UUID.randomUUID(), false, "order-1");
        StoredResponse r = response();
        insert(scope, r);

        IdempotencyRecordStore.Found found = store.find(scope).orElseThrow();
        assertThat(found.fingerprint()).isEqualTo(FP);
        assertThat(found.response().status()).isEqualTo(201);
        assertThat(found.response().resourceId()).isEqualTo(r.resourceId());
        assertThat(found.response().body()).isEqualTo(r.body()); // exact bytes, not normalised

        assertThatThrownBy(() -> insert(scope, response()))
                .isInstanceOf(DuplicateKeyException.class);
    }

    @Test
    void keysCompareExactlyNotCaseInsensitively() {
        UUID merchant = UUID.randomUUID();
        insert(new IdempotencyScope(merchant, false, "order-1"), response());
        insert(new IdempotencyScope(merchant, false, "Order-1"), response()); // no duplicate

        assertThat(store.find(new IdempotencyScope(merchant, false, "ORDER-1"))).isEmpty();
        assertThat(store.find(new IdempotencyScope(merchant, true, "order-1"))).isEmpty();
    }

    @Test
    void checkConstraintsRejectImpossibleRows() {
        String insert =
                "INSERT INTO idempotency_records (merchant_id, livemode, idempotency_key,"
                        + " request_method, request_path, request_fingerprint, resource_type,"
                        + " resource_id, response_status, response_body, created_at, expires_at)"
                        + " VALUES (?, 0, ?, 'POST', '/v1/payments', ?, 'payment', ?, ?, '{}',"
                        + " '2026-12-14 10:00:00', ?)";
        byte[] id = bytes(UUID.randomUUID());
        String ok = "2026-12-21 10:00:00";

        assertRejected(
                "chk_idem_status",
                () -> jdbc.update(insert, bytes(UUID.randomUUID()), "k", FP, id, 500, ok));
        assertRejected(
                "chk_idem_fp",
                () -> jdbc.update(insert, bytes(UUID.randomUUID()), "k", "XYZ", id, 201, ok));
        assertRejected(
                "chk_idem_key",
                () -> jdbc.update(insert, bytes(UUID.randomUUID()), "has space", FP, id, 201, ok));
        assertRejected(
                "chk_idem_body",
                () ->
                        jdbc.update(
                                insert.replace("'{}'", "'not json'"),
                                bytes(UUID.randomUUID()),
                                "k",
                                FP,
                                id,
                                201,
                                ok));
        assertRejected(
                "chk_idem_expiry",
                () ->
                        jdbc.update(
                                insert,
                                bytes(UUID.randomUUID()),
                                "k",
                                FP,
                                id,
                                201,
                                "2026-12-14 09:00:00"));
    }

    private static void assertRejected(String constraint, Runnable insert) {
        // MySQL error 3819 isn't in Spring's MySQL error-code table (see Phase 3 doc §13.2).
        assertThatThrownBy(insert::run)
                .isInstanceOf(DataAccessException.class)
                .hasMessageContaining("Check constraint '" + constraint + "'");
    }
}
