package com.paystream.notification.it;

import static org.assertj.core.api.Assertions.assertThat;

import com.paystream.common.id.IdPrefix;
import com.paystream.common.id.PublicIds;
import com.paystream.notification.endpoint.Endpoint;
import com.paystream.notification.infrastructure.Binary;
import com.paystream.notification.infrastructure.EndpointStore;
import com.paystream.notification.secret.SecretCipher;
import com.paystream.notification.support.AbstractNotificationIT;
import com.paystream.test.passport.TestPassports;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/** {@code /v1/webhook-endpoints} end to end (design §5.1, §2.7, §2.10, §2.11). */
class EndpointApiIT extends AbstractNotificationIT {

    static final String PATH = "/v1/webhook-endpoints";

    @Autowired EndpointStore store;
    @Autowired SecretCipher cipher;

    String merchant;
    String testKey;
    String liveKey;

    @BeforeEach
    void newMerchant() {
        merchant = PublicIds.newId(IdPrefix.MERCHANT);
        testKey = TestPassports.apiKey(merchant, PublicIds.newId(IdPrefix.API_KEY), "test");
        liveKey = TestPassports.apiKey(merchant, PublicIds.newId(IdPrefix.API_KEY), "live");
    }

    String user(String role) {
        return TestPassports.user(merchant, PublicIds.newId(IdPrefix.MERCHANT_USER), role);
    }

    static Map<String, Object> endpoint(String url, String... events) {
        return Map.of("url", url, "enabled_events", List.of(events));
    }

    Response create(String passport, Map<String, Object> body) {
        return call("POST", PATH, passport, body);
    }

    @Test
    void createReturnsTheSecretOnceAndStoresItEncrypted() {
        Response r =
                create(
                        testKey,
                        Map.of(
                                "url", "https://hooks.example.com/paystream",
                                "description", "orders service",
                                "enabled_events", List.of("payment.captured", "refund.succeeded")));

        assertThat(r.status()).isEqualTo(201);
        String id = r.text("id");
        assertThat(id).startsWith("whe_");
        assertThat(r.headers().firstValue("Location")).hasValue(PATH + "/" + id);
        assertThat(r.headers().firstValue("Cache-Control"))
                .hasValueSatisfying(v -> assertThat(v).contains("no-store"));
        assertThat(r.text("object")).isEqualTo("webhook_endpoint");
        assertThat(r.body().path("livemode").asBoolean()).isFalse();
        assertThat(r.text("status")).isEqualTo("enabled");
        assertThat(r.text("description")).isEqualTo("orders service");
        assertThat(r.body().path("enabled_events").toString())
                .isEqualTo("[\"payment.captured\",\"refund.succeeded\"]");
        String secret = r.text("secret");
        assertThat(secret).startsWith("whsec_");

        // never shown again
        Response get = call("GET", PATH + "/" + id, testKey, null);
        assertThat(get.status()).isEqualTo(200);
        assertThat(get.body().has("secret")).isFalse();

        // at rest: encrypted, not the plaintext; decrypts only with this endpoint's id
        UUID uuid = PublicIds.decode(IdPrefix.WEBHOOK_ENDPOINT, id);
        Endpoint row = store.find(merchantUuid(), uuid).orElseThrow();
        assertThat(new String(row.secretCiphertext(), java.nio.charset.StandardCharsets.ISO_8859_1))
                .doesNotContain(secret.substring(6));
        assertThat(cipher.decrypt(row.secretCiphertext(), row.secretKeyId(), Binary.bytes(uuid)))
                .isEqualTo(secret);
    }

    @Test
    void ssrfUrlsAreRefusedAtRegistration() {
        for (String url :
                List.of(
                        "http://hooks.example.com/h",
                        "https://internal.example.com/h",
                        "https://metadata.example.com/latest/meta-data/",
                        "https://unknown.example.com/h",
                        "https://10.0.0.8/h",
                        "https://[::ffff:127.0.0.1]/h",
                        "https://user:pw@hooks.example.com/h")) {
            Response r = create(testKey, endpoint(url, "*"));
            assertThat(r.status()).as(url).isEqualTo(422);
            assertThat(r.text("code")).as(url).isEqualTo("URL_NOT_ALLOWED");
        }
        assertThat(count()).isZero();
    }

    @Test
    void localhostIsAllowedForTestModeOnlyWhenSwitchedOn() {
        assertThat(create(testKey, endpoint("http://localhost:9000/hooks", "*")).status())
                .isEqualTo(201);
        Response live = create(liveKey, endpoint("http://localhost:9000/hooks", "*"));
        assertThat(live.status()).isEqualTo(422);
        assertThat(live.text("code")).isEqualTo("URL_NOT_ALLOWED");
    }

    @Test
    void unknownEventTypesAreRefused() {
        Response r = create(testKey, endpoint("https://hooks.example.com/h", "payment.created"));
        assertThat(r.status()).isEqualTo(422);
        assertThat(r.text("code")).isEqualTo("UNKNOWN_EVENT_TYPE");
        assertThat(create(testKey, Map.of("url", "https://hooks.example.com/h")).status())
                .isEqualTo(400);
    }

    @Test
    void sixteenPerModeThenRefusedAndDeletedOnesDoNotCount() {
        String first = null;
        for (int i = 0; i < 16; i++) {
            Response r = create(testKey, endpoint("https://hooks.example.com/" + i, "*"));
            assertThat(r.status()).isEqualTo(201);
            first = first == null ? r.text("id") : first;
        }
        Response seventeenth = create(testKey, endpoint("https://hooks.example.com/x", "*"));
        assertThat(seventeenth.status()).isEqualTo(409);
        assertThat(seventeenth.text("code")).isEqualTo("ENDPOINT_LIMIT_REACHED");

        // the other mode has its own limit
        assertThat(create(liveKey, endpoint("https://hooks.example.com/live", "*")).status())
                .isEqualTo(201);

        assertThat(call("DELETE", PATH + "/" + first, testKey, null).status()).isEqualTo(204);
        assertThat(create(testKey, endpoint("https://hooks.example.com/x", "*")).status())
                .isEqualTo(201);
    }

    @Test
    void anApiKeySeesOnlyItsModeAndUsersChooseTheMode() {
        String testId = create(testKey, endpoint("https://hooks.example.com/t", "*")).text("id");
        String liveId = create(liveKey, endpoint("https://hooks.example.com/l", "*")).text("id");

        assertThat(ids(call("GET", PATH, testKey, null))).containsExactly(testId);
        assertThat(ids(call("GET", PATH, liveKey, null))).containsExactly(liveId);
        assertThat(call("GET", PATH + "/" + liveId, testKey, null).status()).isEqualTo(404);
        assertThat(call("DELETE", PATH + "/" + liveId, testKey, null).status()).isEqualTo(404);
        Response mismatch = call("GET", PATH + "?livemode=true", testKey, null);
        assertThat(mismatch.status()).isEqualTo(403);
        assertThat(mismatch.text("code")).isEqualTo("MODE_MISMATCH");
        Response createMismatch =
                create(
                        testKey,
                        Map.of(
                                "url",
                                "https://hooks.example.com/t",
                                "enabled_events",
                                List.of("*"),
                                "livemode",
                                true));
        assertThat(createMismatch.text("code")).isEqualTo("MODE_MISMATCH");

        // users: both modes, newest first; a filter; livemode required on create
        String viewer = user("VIEWER");
        assertThat(ids(call("GET", PATH, viewer, null))).containsExactly(liveId, testId);
        assertThat(ids(call("GET", PATH + "?livemode=false", viewer, null)))
                .containsExactly(testId);
        String dev = user("DEVELOPER");
        assertThat(create(dev, endpoint("https://hooks.example.com/u", "*")).status())
                .isEqualTo(400);
        Response byUser =
                create(
                        dev,
                        Map.of(
                                "url",
                                "https://hooks.example.com/u",
                                "enabled_events",
                                List.of("*"),
                                "livemode",
                                true));
        assertThat(byUser.status()).isEqualTo(201);
        assertThat(byUser.body().path("livemode").asBoolean()).isTrue();
    }

    @Test
    void rolesAndCallerTypes() {
        String id = create(testKey, endpoint("https://hooks.example.com/r", "*")).text("id");
        Map<String, Object> body =
                Map.of(
                        "url",
                        "https://hooks.example.com/v",
                        "enabled_events",
                        List.of("*"),
                        "livemode",
                        false);

        String viewer = user("VIEWER");
        assertThat(call("GET", PATH + "/" + id, viewer, null).status()).isEqualTo(200);
        Response denied = create(viewer, body);
        assertThat(denied.status()).isEqualTo(403);
        assertThat(denied.text("code")).isEqualTo("INSUFFICIENT_ROLE");
        assertThat(call("PATCH", PATH + "/" + id, viewer, Map.of("disabled", true)).status())
                .isEqualTo(403);
        assertThat(call("DELETE", PATH + "/" + id, viewer, null).status()).isEqualTo(403);
        assertThat(call("POST", PATH + "/" + id + "/rotate-secret", viewer, null).status())
                .isEqualTo(403);

        for (String role : List.of("OWNER", "ADMIN", "DEVELOPER")) {
            assertThat(create(user(role), body).status()).as(role).isEqualTo(201);
        }

        assertThat(call("GET", PATH, null, null).status()).isEqualTo(401);
        assertThat(call("GET", PATH, TestPassports.anonymous("203.0.113.9"), null).status())
                .isEqualTo(403);
        assertThat(call("GET", PATH, TestPassports.service(), null).status()).isEqualTo(403);
    }

    @Test
    void anotherMerchantsOrAMalformedIdIs404() {
        String id = create(testKey, endpoint("https://hooks.example.com/m", "*")).text("id");
        String other = PublicIds.newId(IdPrefix.MERCHANT);
        String theirKey = TestPassports.apiKey(other, PublicIds.newId(IdPrefix.API_KEY), "test");
        String theirOwner =
                TestPassports.user(other, PublicIds.newId(IdPrefix.MERCHANT_USER), "OWNER");

        assertThat(call("GET", PATH + "/" + id, theirKey, null).status()).isEqualTo(404);
        assertThat(call("GET", PATH + "/" + id, theirOwner, null).status()).isEqualTo(404);
        assertThat(call("PATCH", PATH + "/" + id, theirOwner, Map.of("disabled", true)).status())
                .isEqualTo(404);
        assertThat(call("DELETE", PATH + "/" + id, theirKey, null).status()).isEqualTo(404);
        assertThat(call("POST", PATH + "/" + id + "/rotate-secret", theirKey, null).status())
                .isEqualTo(404);
        assertThat(ids(call("GET", PATH, theirKey, null))).isEmpty();

        assertThat(call("GET", PATH + "/whe_nope", testKey, null).status()).isEqualTo(404);
        assertThat(
                        call("GET", PATH + "/" + PublicIds.newId(IdPrefix.PAYMENT), testKey, null)
                                .status())
                .isEqualTo(404);
        // still there for its owner
        assertThat(call("GET", PATH + "/" + id, testKey, null).text("status")).isEqualTo("enabled");
    }

    @Test
    void patchDisableEnableAndChangeFields() {
        String id =
                create(testKey, endpoint("https://hooks.example.com/p", "payment.captured"))
                        .text("id");

        Response disabled = call("PATCH", PATH + "/" + id, testKey, Map.of("disabled", true));
        assertThat(disabled.status()).isEqualTo(200);
        assertThat(disabled.text("status")).isEqualTo("disabled");
        assertThat(disabled.text("disabled_reason")).isEqualTo("manual");

        Response changed =
                call(
                        "PATCH",
                        PATH + "/" + id,
                        testKey,
                        Map.of(
                                "disabled",
                                false,
                                "url",
                                "https://other.example.com/p2",
                                "description",
                                "new",
                                "enabled_events",
                                List.of("refund.failed")));
        assertThat(changed.text("status")).isEqualTo("enabled");
        assertThat(changed.text("disabled_reason")).isNull();
        assertThat(changed.text("url")).isEqualTo("https://other.example.com/p2");
        assertThat(changed.text("description")).isEqualTo("new");
        assertThat(changed.body().path("enabled_events").toString())
                .isEqualTo("[\"refund.failed\"]");

        // a URL change is checked again; nothing changes when it fails
        Response ssrf =
                call(
                        "PATCH",
                        PATH + "/" + id,
                        testKey,
                        Map.of("url", "https://internal.example.com/p"));
        assertThat(ssrf.status()).isEqualTo(422);
        assertThat(call("GET", PATH + "/" + id, testKey, null).text("url"))
                .isEqualTo("https://other.example.com/p2");

        // an empty description clears it; absent fields stay
        Response cleared = call("PATCH", PATH + "/" + id, testKey, Map.of("description", ""));
        assertThat(cleared.text("description")).isNull();
        assertThat(cleared.text("url")).isEqualTo("https://other.example.com/p2");
    }

    @Test
    void reEnablingAFailingEndpointClearsFailingSince() {
        String id = create(testKey, endpoint("https://hooks.example.com/f", "*")).text("id");
        byte[] uuid = Binary.bytes(PublicIds.decode(IdPrefix.WEBHOOK_ENDPOINT, id));
        // what the delivery scheduler does in 10b
        jdbc.update(
                "UPDATE webhook_endpoints SET status = 'DISABLED', disabled_reason = 'FAILING',"
                        + " failing_since = NOW(6) - INTERVAL 3 DAY WHERE id = ?",
                uuid);
        assertThat(call("GET", PATH + "/" + id, testKey, null).text("disabled_reason"))
                .isEqualTo("failing");

        call("PATCH", PATH + "/" + id, testKey, Map.of("disabled", false));

        assertThat(
                        jdbc.queryForObject(
                                "SELECT failing_since IS NULL FROM webhook_endpoints WHERE id = ?",
                                Boolean.class,
                                uuid))
                .isTrue();
    }

    /**
     * The worker sets failing_since without bumping the version. A merchant's PATCH that read the
     * row before must not write the old (null) value back over it: a lost update would keep a dead
     * endpoint from ever being auto-disabled.
     */
    @Test
    void aMerchantEditDoesNotUndoTheWorkersFailingSince() {
        String id = create(testKey, endpoint("https://hooks.example.com/lu", "*")).text("id");
        UUID uuid = PublicIds.decode(IdPrefix.WEBHOOK_ENDPOINT, id);
        Endpoint readByThePatch = store.find(merchantUuid(), uuid).orElseThrow();

        jdbc.update(
                "UPDATE webhook_endpoints SET failing_since = NOW(6) WHERE id = ?",
                Binary.bytes(uuid)); // the worker, in between

        assertThat(store.update(readByThePatch, false)).isTrue(); // same version: it wins
        assertThat(
                        jdbc.queryForObject(
                                "SELECT failing_since IS NOT NULL FROM webhook_endpoints WHERE id ="
                                        + " ?",
                                Boolean.class,
                                Binary.bytes(uuid)))
                .isTrue();
    }

    @Test
    void deleteKeepsTheRowButHidesIt() {
        String id = create(testKey, endpoint("https://hooks.example.com/d", "*")).text("id");

        assertThat(call("DELETE", PATH + "/" + id, testKey, null).status()).isEqualTo(204);

        assertThat(call("GET", PATH + "/" + id, testKey, null).status()).isEqualTo(404);
        assertThat(ids(call("GET", PATH, testKey, null))).isEmpty();
        assertThat(call("DELETE", PATH + "/" + id, testKey, null).status()).isEqualTo(404);
        assertThat(
                        jdbc.queryForObject(
                                "SELECT status FROM webhook_endpoints WHERE id = ?",
                                String.class,
                                Binary.bytes(PublicIds.decode(IdPrefix.WEBHOOK_ENDPOINT, id))))
                .isEqualTo("DELETED");
    }

    @Test
    void rotationKeepsThePreviousSecretForTheOverlap() {
        Response created = create(testKey, endpoint("https://hooks.example.com/s", "*"));
        String id = created.text("id");
        String first = created.text("secret");
        UUID uuid = PublicIds.decode(IdPrefix.WEBHOOK_ENDPOINT, id);

        Instant before = Instant.now();
        Response rotated =
                call(
                        "POST",
                        PATH + "/" + id + "/rotate-secret",
                        testKey,
                        Map.of("expire_previous_in", "PT2H"));
        assertThat(rotated.status()).isEqualTo(200);
        assertThat(rotated.headers().firstValue("Cache-Control"))
                .hasValueSatisfying(v -> assertThat(v).contains("no-store"));
        String second = rotated.text("secret");
        assertThat(second).startsWith("whsec_").isNotEqualTo(first);
        Instant expires = Instant.parse(rotated.text("previous_secret_expires_at"));
        assertThat(expires)
                .isBetween(
                        before.plus(Duration.ofHours(2)).minusSeconds(5),
                        Instant.now().plus(Duration.ofHours(2)));

        Endpoint row = store.find(merchantUuid(), uuid).orElseThrow();
        byte[] aad = Binary.bytes(uuid);
        assertThat(cipher.decrypt(row.secretCiphertext(), row.secretKeyId(), aad))
                .isEqualTo(second);
        assertThat(cipher.decrypt(row.previousCiphertext(), row.previousKeyId(), aad))
                .isEqualTo(first);

        // a second rotation: at most two secrets, the oldest is gone
        String third =
                call("POST", PATH + "/" + id + "/rotate-secret", testKey, null).text("secret");
        row = store.find(merchantUuid(), uuid).orElseThrow();
        assertThat(cipher.decrypt(row.secretCiphertext(), row.secretKeyId(), aad)).isEqualTo(third);
        assertThat(cipher.decrypt(row.previousCiphertext(), row.previousKeyId(), aad))
                .isEqualTo(second);

        // PT0S: the previous secret stops at once
        Response now =
                call(
                        "POST",
                        PATH + "/" + id + "/rotate-secret",
                        testKey,
                        Map.of("expire_previous_in", "PT0S"));
        assertThat(now.text("previous_secret_expires_at")).isNull();
        assertThat(store.find(merchantUuid(), uuid).orElseThrow().previousCiphertext()).isNull();

        // more than 24 h, negative or not a duration: 400
        for (String bad : List.of("PT25H", "-PT1H", "tomorrow")) {
            Response r =
                    call(
                            "POST",
                            PATH + "/" + id + "/rotate-secret",
                            testKey,
                            Map.of("expire_previous_in", bad));
            assertThat(r.status()).as(bad).isEqualTo(400);
        }
    }

    @Test
    void concurrentUpdatesDoNotSilentlyOverwrite() {
        String id = create(testKey, endpoint("https://hooks.example.com/c", "*")).text("id");
        UUID uuid = PublicIds.decode(IdPrefix.WEBHOOK_ENDPOINT, id);
        Endpoint stale = store.find(merchantUuid(), uuid).orElseThrow();

        call("PATCH", PATH + "/" + id, testKey, Map.of("description", "first"));

        assertThat(store.update(stale, false)).isFalse(); // version moved on
        assertThat(call("GET", PATH + "/" + id, testKey, null).text("description"))
                .isEqualTo("first");
    }

    private UUID merchantUuid() {
        return PublicIds.decode(IdPrefix.MERCHANT, merchant);
    }

    private int count() {
        Integer n =
                jdbc.queryForObject(
                        "SELECT COUNT(*) FROM webhook_endpoints WHERE merchant_id = ?",
                        Integer.class,
                        Binary.bytes(merchantUuid()));
        return n == null ? 0 : n;
    }

    private static List<String> ids(Response r) {
        assertThat(r.status()).isEqualTo(200);
        assertThat(r.text("object")).isEqualTo("list");
        return r.body().path("data").valueStream().map(n -> n.path("id").asString()).toList();
    }
}
