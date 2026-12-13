package com.paystream.merchant.api;

import static org.assertj.core.api.Assertions.assertThat;

import com.paystream.common.id.IdPrefix;
import com.paystream.common.id.PublicIds;
import com.paystream.merchant.infrastructure.ApiKeyCacheInvalidator;
import com.paystream.merchant.security.ApiKeyFormat;
import com.paystream.merchant.support.AbstractIntegrationTest;
import com.paystream.merchant.support.TestPassports;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.listener.ChannelTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;

class ApiKeyIT extends AbstractIntegrationTest {

    @Autowired StringRedisTemplate redis;
    @Autowired RedisConnectionFactory redisConnectionFactory;

    @Test
    void createdKeyIsShownOnceAndVerifies() {
        Tenant t = registerTenant();

        Response created = createKey(t.ownerPassport(), "checkout-server", "test");

        assertThat(created.status()).isEqualTo(201);
        assertThat(created.header("Cache-Control")).contains("no-store");
        String secret = created.body().path("secret").asString();
        assertThat(ApiKeyFormat.parse(secret)).isPresent();
        assertThat(created.body().path("id").asString()).startsWith("key_");
        assertThat(secret).startsWith(created.body().path("prefix").asString() + "_");

        Response list = get("/v1/api-keys", t.ownerPassport());
        assertThat(list.status()).isEqualTo(200);
        assertThat(list.body().path("data")).hasSize(1);
        assertThat(list.raw().body()).doesNotContain(secret.substring(21)); // never the secret
        assertThat(list.body().path("data").get(0).path("status").asString()).isEqualTo("ACTIVE");

        // Only the HMAC is stored, never the secret.
        String stored =
                jdbc.queryForObject(
                        "SELECT secret_hash FROM api_keys WHERE id = ?",
                        String.class,
                        uuidBytes(created.body().path("id").asString()));
        assertThat(stored).hasSize(64).doesNotContain(secret.substring(21, 64));

        Response verified = verify(secret);
        assertThat(verified.status()).isEqualTo(200);
        assertThat(verified.body().path("merchant_id").asString()).isEqualTo(t.merchantId());
        assertThat(verified.body().path("mode").asString()).isEqualTo("test");
        assertThat(
                        get("/v1/api-keys", t.ownerPassport())
                                .body()
                                .path("data")
                                .get(0)
                                .path("last_used_at")
                                .isNull())
                .isFalse();
    }

    @Test
    void verificationRejectsTamperedAndUnknownKeys() {
        Tenant t = registerTenant();
        String secret = createKey(t.ownerPassport(), "k", "test").body().path("secret").asString();

        assertThat(verify("ps_test_garbage").status()).isEqualTo(401);
        String otherWithSamePrefix =
                ApiKeyFormat.generate(com.paystream.merchant.domain.ApiKey.Mode.TEST).plaintext();
        assertThat(verify(otherWithSamePrefix).status()).isEqualTo(401);
        assertThat(verify(secret).status()).isEqualTo(200);
    }

    @Test
    void liveKeysNeedLiveModeAndOwnerOrAdmin() {
        Tenant t = registerTenant();

        Response notEnabled = createKey(t.ownerPassport(), "live", "live");
        assertThat(notEnabled.status()).isEqualTo(403);
        assertThat(notEnabled.code()).isEqualTo("LIVE_MODE_NOT_ENABLED");

        jdbc.update(
                "UPDATE merchants SET live_mode_enabled = TRUE WHERE id = ?",
                (Object) PublicIdsBytes.of(IdPrefix.MERCHANT, t.merchantId()));
        assertThat(createKey(t.passport("ADMIN"), "live", "live").status()).isEqualTo(201);

        Response developer = createKey(t.passport("DEVELOPER"), "live", "live");
        assertThat(developer.status()).isEqualTo(403);
        assertThat(developer.code()).isEqualTo("INSUFFICIENT_ROLE");
    }

    @Test
    void roleMatrixForTestKeys() {
        Tenant t = registerTenant();
        assertThat(createKey(t.passport("DEVELOPER"), "dev", "test").status()).isEqualTo(201);
        assertThat(createKey(t.passport("VIEWER"), "viewer", "test").code())
                .isEqualTo("INSUFFICIENT_ROLE");
        assertThat(get("/v1/api-keys", t.passport("VIEWER")).status()).isEqualTo(200);
    }

    @Test
    void apiKeysCannotManageApiKeys() {
        Tenant t = registerTenant();
        String keyId = createKey(t.ownerPassport(), "k", "test").body().path("id").asString();
        String keyPassport = TestPassports.apiKey(t.merchantId(), keyId, "test");

        Response r = createKey(keyPassport, "escalation", "test");
        assertThat(r.status()).isEqualTo(403);
        assertThat(r.code()).isEqualTo("FORBIDDEN");
        assertThat(delete("/v1/api-keys/" + keyId, keyPassport).status()).isEqualTo(403);
        // ...but an API key may read its merchant profile.
        assertThat(get("/v1/merchants/me", keyPassport).status()).isEqualTo(200);
    }

    @Test
    void atMostTenUsableKeysPerMode() {
        Tenant t = registerTenant();
        for (int i = 0; i < 10; i++) {
            assertThat(createKey(t.ownerPassport(), "k" + i, "test").status()).isEqualTo(201);
        }
        Response eleventh = createKey(t.ownerPassport(), "k10", "test");
        assertThat(eleventh.status()).isEqualTo(422);
        assertThat(eleventh.code()).isEqualTo("API_KEY_LIMIT_REACHED");
    }

    @Test
    void rotationKeepsTheOldKeyWorkingDuringTheGracePeriod() {
        Tenant t = registerTenant();
        Response original = createKey(t.ownerPassport(), "k", "test");
        String oldId = original.body().path("id").asString();
        String oldSecret = original.body().path("secret").asString();

        Response rotated =
                post(
                        "/v1/api-keys/" + oldId + "/rotate",
                        t.ownerPassport(),
                        Map.of("expire_previous_in_hours", 24));

        assertThat(rotated.status()).isEqualTo(201);
        assertThat(rotated.body().path("name").asString()).isEqualTo("k");
        assertThat(verify(oldSecret).status()).isEqualTo(200);
        assertThat(verify(rotated.body().path("secret").asString()).status()).isEqualTo(200);
        Response list = get("/v1/api-keys", t.ownerPassport());
        assertThat(list.body().path("data").findValuesAsString("status"))
                .containsExactlyInAnyOrder("ACTIVE", "EXPIRING");

        // Grace period over:
        jdbc.update(
                "UPDATE api_keys SET expires_at = NOW(6) - INTERVAL 1 SECOND WHERE id = ?",
                (Object) uuidBytes(oldId));
        assertThat(verify(oldSecret).status()).isEqualTo(401);
        assertThat(
                        get("/v1/api-keys", t.ownerPassport())
                                .body()
                                .path("data")
                                .findValuesAsString("status"))
                .contains("EXPIRED");
    }

    @Test
    void rotationWithZeroGraceRevokesImmediately() {
        Tenant t = registerTenant();
        Response original = createKey(t.ownerPassport(), "leaked", "test");

        post(
                "/v1/api-keys/" + original.body().path("id").asString() + "/rotate",
                t.ownerPassport(),
                Map.of("expire_previous_in_hours", 0));

        assertThat(verify(original.body().path("secret").asString()).status()).isEqualTo(401);
    }

    @Test
    void revocationIsImmediateAndBroadcastToGateways() throws Exception {
        Tenant t = registerTenant();
        Response created = createKey(t.ownerPassport(), "k", "test");
        String id = created.body().path("id").asString();
        String prefix = created.body().path("prefix").asString().substring(8);
        redis.opsForValue().set(ApiKeyCacheInvalidator.CACHE_KEY_PREFIX + prefix, "cached");

        BlockingQueue<String> messages = new LinkedBlockingQueue<>();
        RedisMessageListenerContainer listener = new RedisMessageListenerContainer();
        listener.setConnectionFactory(redisConnectionFactory);
        listener.addMessageListener(
                (message, pattern) ->
                        messages.add(new String(message.getBody(), StandardCharsets.UTF_8)),
                new ChannelTopic(ApiKeyCacheInvalidator.REVOCATION_CHANNEL));
        listener.afterPropertiesSet();
        listener.start();
        try {
            Thread.sleep(300); // let the SUBSCRIBE complete
            assertThat(delete("/v1/api-keys/" + id, t.ownerPassport()).status()).isEqualTo(204);

            assertThat(messages.poll(5, TimeUnit.SECONDS)).isEqualTo(prefix);
            assertThat(redis.hasKey(ApiKeyCacheInvalidator.CACHE_KEY_PREFIX + prefix)).isFalse();
            assertThat(verify(created.body().path("secret").asString()).status()).isEqualTo(401);
            // Idempotent:
            assertThat(delete("/v1/api-keys/" + id, t.ownerPassport()).status()).isEqualTo(204);
        } finally {
            listener.stop();
            listener.destroy();
        }
    }

    @Test
    void otherTenantsKeysAreNotFound() {
        Tenant a = registerTenant();
        Tenant b = registerTenant();
        String aKey = createKey(a.ownerPassport(), "k", "test").body().path("id").asString();

        assertThat(delete("/v1/api-keys/" + aKey, b.ownerPassport()).status()).isEqualTo(404);
        assertThat(post("/v1/api-keys/" + aKey + "/rotate", b.ownerPassport(), Map.of()).status())
                .isEqualTo(404);
        assertThat(get("/v1/api-keys", b.ownerPassport()).body().path("data")).isEmpty();
    }

    @Test
    void internalVerificationRequiresAServicePassport() {
        Tenant t = registerTenant();
        String secret = createKey(t.ownerPassport(), "k", "test").body().path("secret").asString();
        Map<String, String> body = Map.of("api_key", secret);

        assertThat(post("/internal/v1/api-keys/verify", null, body).status()).isEqualTo(401);
        assertThat(post("/internal/v1/api-keys/verify", t.ownerPassport(), body).status())
                .isEqualTo(403);
        assertThat(post("/internal/v1/api-keys/verify", TestPassports.service(), body).status())
                .isEqualTo(200);
    }

    @Test
    void keyCreationIsAudited() {
        Tenant t = registerTenant();
        createKey(t.ownerPassport(), "k", "test");

        Response audit = get("/v1/audit-events", t.ownerPassport());
        assertThat(audit.body().path("data").findValuesAsString("action"))
                .containsExactly("API_KEY_CREATED", "MERCHANT_REGISTERED"); // newest first
        assertThat(audit.body().path("data").get(0).path("actor_id").asString())
                .isEqualTo(t.ownerId());
    }

    private Response createKey(String passport, String name, String mode) {
        return post("/v1/api-keys", passport, Map.of("name", name, "mode", mode));
    }

    private Response verify(String key) {
        return post(
                "/internal/v1/api-keys/verify", TestPassports.service(), Map.of("api_key", key));
    }

    private static byte[] uuidBytes(String keyId) {
        return PublicIdsBytes.of(IdPrefix.API_KEY, keyId);
    }

    /** UUID to the BINARY(16) layout used in the tables. */
    static final class PublicIdsBytes {
        static byte[] of(IdPrefix prefix, String publicId) {
            java.util.UUID u = PublicIds.decode(prefix, publicId);
            return java.nio.ByteBuffer.allocate(16)
                    .putLong(u.getMostSignificantBits())
                    .putLong(u.getLeastSignificantBits())
                    .array();
        }
    }
}
