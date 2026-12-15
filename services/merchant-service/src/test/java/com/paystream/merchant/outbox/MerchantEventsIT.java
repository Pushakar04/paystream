package com.paystream.merchant.outbox;

import static org.assertj.core.api.Assertions.assertThat;

import com.paystream.common.id.IdPrefix;
import com.paystream.common.id.PublicIds;
import com.paystream.events.EventEnvelope;
import com.paystream.events.EventType;
import com.paystream.events.merchant.ApiKeyCreatedV1;
import com.paystream.events.merchant.ApiKeyRevokedV1;
import com.paystream.events.merchant.MerchantRegisteredV1;
import com.paystream.events.merchant.MerchantStatus;
import com.paystream.merchant.support.AbstractIntegrationTest;
import com.paystream.test.outbox.OutboxTable;
import java.nio.ByteBuffer;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** Phase 6 design §2.3: each merchant/key change writes exactly its events, same transaction. */
class MerchantEventsIT extends AbstractIntegrationTest {

    private List<EventEnvelope> merchantEvents(String merchantId) {
        return OutboxTable.events(jdbc, IdPrefix.MERCHANT, merchantId);
    }

    private List<EventEnvelope> keyEvents(String keyId) {
        return OutboxTable.events(jdbc, IdPrefix.API_KEY, keyId);
    }

    private String createTestKey(Tenant t) {
        Response r = post("/v1/api-keys", t.ownerPassport(), Map.of("name", "k", "mode", "test"));
        assertThat(r.status()).isEqualTo(201);
        return r.body().path("id").asString();
    }

    @Test
    void registeringWritesMerchantRegistered() {
        Tenant t = registerTenant();

        List<EventEnvelope> events = merchantEvents(t.merchantId());

        assertThat(events).hasSize(1);
        EventEnvelope e = events.get(0);
        assertThat(e.type()).isEqualTo(EventType.MERCHANT_REGISTERED_V1);
        assertThat(e.merchantId()).isEqualTo(t.merchantId());
        assertThat(e.livemode()).isNull(); // a merchant exists in both modes
        assertThat(e.aggregateVersion()).isEqualTo(1);
        assertThat(e.producer()).isEqualTo("merchant-service");
        assertThat(e.correlationId()).isNotBlank();
        assertThat(((MerchantRegisteredV1) e.data()).status()).isEqualTo(MerchantStatus.ACTIVE);
    }

    @Test
    void aFailedRegistrationWritesNothing() {
        Tenant t = registerTenant();
        int before = OutboxTable.count(jdbc);

        Response duplicate = post("/v1/merchants", null, registerBody(t.ownerEmail()));

        assertThat(duplicate.status()).isEqualTo(409);
        assertThat(OutboxTable.count(jdbc)).isEqualTo(before);
    }

    @Test
    void creatingAKeyWritesApiKeyCreated() {
        Tenant t = registerTenant();

        String keyId = createTestKey(t);

        List<EventEnvelope> events = keyEvents(keyId);
        assertThat(events).hasSize(1);
        EventEnvelope e = events.get(0);
        assertThat(e.type()).isEqualTo(EventType.API_KEY_CREATED_V1);
        assertThat(e.merchantId()).isEqualTo(t.merchantId());
        assertThat(e.livemode()).isFalse();
        assertThat(e.aggregateVersion()).isEqualTo(1);
        String prefix =
                jdbc.queryForObject(
                        "SELECT key_prefix FROM api_keys WHERE id = ?",
                        String.class,
                        (Object) bytes(PublicIds.decode(IdPrefix.API_KEY, keyId)));
        assertThat(((ApiKeyCreatedV1) e.data()).keyPrefix()).isEqualTo(prefix);
    }

    @Test
    void revokingWritesOneApiKeyRevokedEvenWhenRepeated() {
        Tenant t = registerTenant();
        String keyId = createTestKey(t);

        assertThat(delete("/v1/api-keys/" + keyId, t.ownerPassport()).status()).isEqualTo(204);
        assertThat(delete("/v1/api-keys/" + keyId, t.ownerPassport()).status()).isEqualTo(204);

        List<EventEnvelope> events = keyEvents(keyId);
        assertThat(events)
                .extracting(EventEnvelope::type)
                .containsExactly(EventType.API_KEY_CREATED_V1, EventType.API_KEY_REVOKED_V1);
        EventEnvelope revoked = events.get(1);
        assertThat(revoked.aggregateVersion()).isEqualTo(2);
        assertThat(((ApiKeyRevokedV1) revoked.data()).keyPrefix())
                .isEqualTo(((ApiKeyCreatedV1) events.get(0).data()).keyPrefix());
    }

    @Test
    void rotatingWithoutGraceRevokesTheOldKeyAndCreatesTheNewOne() {
        Tenant t = registerTenant();
        String oldKey = createTestKey(t);

        Response r =
                post(
                        "/v1/api-keys/" + oldKey + "/rotate",
                        t.ownerPassport(),
                        Map.of("expire_previous_in_hours", 0));

        assertThat(r.status()).isEqualTo(201);
        assertThat(keyEvents(oldKey))
                .extracting(EventEnvelope::type)
                .containsExactly(EventType.API_KEY_CREATED_V1, EventType.API_KEY_REVOKED_V1);
        assertThat(keyEvents(r.body().path("id").asString()))
                .extracting(EventEnvelope::type)
                .containsExactly(EventType.API_KEY_CREATED_V1);
    }

    @Test
    void rotatingWithGraceOnlyCreatesTheNewKey() {
        // Design §2.3: the old key keeps working until its expiry, nothing to announce for it.
        Tenant t = registerTenant();
        String oldKey = createTestKey(t);

        Response r =
                post(
                        "/v1/api-keys/" + oldKey + "/rotate",
                        t.ownerPassport(),
                        Map.of("expire_previous_in_hours", 24));

        assertThat(r.status()).isEqualTo(201);
        assertThat(keyEvents(oldKey))
                .extracting(EventEnvelope::type)
                .containsExactly(EventType.API_KEY_CREATED_V1);
        assertThat(keyEvents(r.body().path("id").asString())).hasSize(1);
    }

    @Test
    void aRefusedKeyCreationWritesNothing() {
        Tenant t = registerTenant();
        int before = OutboxTable.count(jdbc);

        Response live =
                post("/v1/api-keys", t.ownerPassport(), Map.of("name", "k", "mode", "live"));

        assertThat(live.code()).isEqualTo("LIVE_MODE_NOT_ENABLED");
        assertThat(OutboxTable.count(jdbc)).isEqualTo(before);
    }

    private static byte[] bytes(UUID u) {
        return ByteBuffer.allocate(16)
                .putLong(u.getMostSignificantBits())
                .putLong(u.getLeastSignificantBits())
                .array();
    }
}
