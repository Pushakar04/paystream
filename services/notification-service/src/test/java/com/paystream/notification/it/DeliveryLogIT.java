package com.paystream.notification.it;

import static org.assertj.core.api.Assertions.assertThat;

import com.paystream.common.id.IdPrefix;
import com.paystream.common.id.PublicIds;
import com.paystream.events.EventEnvelope;
import com.paystream.notification.support.AbstractDeliveryIT;
import com.paystream.notification.support.StubMerchant.Behaviour;
import com.paystream.test.passport.TestPassports;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CyclicBarrier;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/** The delivery log and manual redelivery (design §2.9, §5.1, §2.11). */
class DeliveryLogIT extends AbstractDeliveryIT {

    static String whd(Delivery d) {
        return PublicIds.encode(IdPrefix.WEBHOOK_DELIVERY, d.id());
    }

    String user(String role) {
        return TestPassports.user(merchant, PublicIds.newId(IdPrefix.MERCHANT_USER), role);
    }

    Response get(String path) {
        return call("GET", path, testKey, null);
    }

    Response redeliver(String passport, Delivery d) {
        return call("POST", "/v1/webhook-deliveries/" + whd(d) + "/redeliver", passport, null);
    }

    static List<String> ids(Response list) {
        List<String> out = new ArrayList<>();
        list.body().path("data").forEach(n -> out.add(n.path("id").asString()));
        return out;
    }

    @Test
    void aDeliveryShowsEveryAttemptAndWhatComesNext() {
        STUB.on("/log", Behaviour.status(503));
        Hook h = stubHook("/log");
        EventEnvelope event = accepted(1);
        deliverDue();
        clock.advance(Duration.ofSeconds(30));
        deliverDue();
        Delivery d = only(event);

        Response r = get("/v1/webhook-deliveries/" + whd(d));
        assertThat(r.status()).isEqualTo(200);
        assertThat(r.text("object")).isEqualTo("webhook_delivery");
        assertThat(r.text("endpoint_id")).isEqualTo(h.id());
        assertThat(r.text("event_id")).isEqualTo(event.eventId());
        assertThat(r.text("event_type")).isEqualTo("payment.captured");
        assertThat(r.text("status")).isEqualTo("pending");
        assertThat(r.body().path("attempt_count").asInt()).isEqualTo(2);
        assertThat(r.text("next_attempt_at")).isEqualTo(d.nextAttemptAt().toString());
        assertThat(r.body().path("attempts")).hasSize(2);
        for (JsonNode a : r.body().path("attempts")) {
            assertThat(a.path("status_code").asInt()).isEqualTo(503);
            assertThat(a.path("error").asString()).isEqualTo("http_status");
            assertThat(a.path("redelivery").asBoolean()).isFalse();
        }
        assertThat(r.body().path("last_attempt").path("attempt").asInt()).isEqualTo(2);

        // the endpoint's log and the event's deliveries show the same delivery, without the list
        Response logPage = get("/v1/webhook-endpoints/" + h.id() + "/deliveries");
        assertThat(ids(logPage)).containsExactly(whd(d));
        assertThat(logPage.body().path("data").get(0).has("attempts")).isFalse();
        assertThat(
                        logPage.body()
                                .path("data")
                                .get(0)
                                .path("last_attempt")
                                .path("status_code")
                                .asInt())
                .isEqualTo(503);
        assertThat(ids(get("/v1/events/" + event.eventId() + "/deliveries")))
                .containsExactly(whd(d));
    }

    @Test
    void theEndpointLogIsNewestFirstPaginatedAndFilterable() {
        Hook h = stubHook("/pages");
        List<Delivery> created = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            created.add(only(accepted(1)));
            clock.advance(Duration.ofMillis(1));
        }
        List<String> newestFirst = created.reversed().stream().map(DeliveryLogIT::whd).toList();
        String path = "/v1/webhook-endpoints/" + h.id() + "/deliveries";

        Response p1 = get(path + "?limit=2");
        Response p2 = get(path + "?limit=2&starting_after=" + ids(p1).getLast());
        Response p3 = get(path + "?limit=2&starting_after=" + ids(p2).getLast());
        assertThat(ids(p1)).containsExactlyElementsOf(newestFirst.subList(0, 2));
        assertThat(ids(p2)).containsExactlyElementsOf(newestFirst.subList(2, 4));
        assertThat(ids(p3)).containsExactlyElementsOf(newestFirst.subList(4, 5));
        assertThat(List.of(p1, p2, p3))
                .extracting(r -> r.body().path("has_more").asBoolean())
                .containsExactly(true, true, false);

        deliverDue(); // all 5 succeed
        STUB.on("/pages", Behaviour.status(500));
        accepted(1);
        deliverDue(); // the 6th fails: pending
        assertThat(ids(get(path + "?status=succeeded"))).hasSize(5);
        assertThat(ids(get(path + "?status=pending"))).hasSize(1);
        assertThat(ids(get(path + "?status=dead"))).isEmpty();

        assertThat(get(path + "?status=failed").status()).isEqualTo(400);
        assertThat(get(path + "?limit=0").status()).isEqualTo(400);
        assertThat(get(path + "?limit=101").status()).isEqualTo(400);
        assertThat(get(path + "?starting_after=pay_123").status()).isEqualTo(400);
        String me = merchant;
        String myKey = testKey;
        newMerchant();
        stubHook("/someone-else");
        Delivery foreign = only(accepted(1));
        merchant = me;
        testKey = myKey;
        assertThat(get(path + "?starting_after=" + whd(foreign)).status())
                .as("a cursor that isn't a delivery of this endpoint")
                .isEqualTo(400);
    }

    @Test
    void theEventIsTheBodyAsSentAndOnlyItsMerchantAndModeSeeIt() {
        stubHook("/event");
        EventEnvelope event = accepted(1);
        deliverDue();
        byte[] sent = STUB.received("/event").getFirst().body();

        Response r = get("/v1/events/" + event.eventId());
        assertThat(r.status()).isEqualTo(200);
        assertThat(r.headers().firstValue("Content-Type"))
                .hasValueSatisfying(v -> assertThat(v).startsWith("application/json"));
        assertThat(r.body().toString().getBytes()).isEqualTo(sent);
        assertThat(call("GET", "/v1/events/" + event.eventId(), user("VIEWER"), null).status())
                .isEqualTo(200);

        assertThat(call("GET", "/v1/events/" + event.eventId(), liveKey, null).status())
                .as("a live key doesn't see test events")
                .isEqualTo(404);
        assertThat(get("/v1/events/evt_nope").status()).isEqualTo(404);
        assertThat(get("/v1/events/" + PublicIds.newId(IdPrefix.EVENT)).status()).isEqualTo(404);
        String theirs =
                TestPassports.apiKey(
                        PublicIds.newId(IdPrefix.MERCHANT),
                        PublicIds.newId(IdPrefix.API_KEY),
                        "test");
        assertThat(call("GET", "/v1/events/" + event.eventId(), theirs, null).status())
                .isEqualTo(404);
        assertThat(
                        call("GET", "/v1/events/" + event.eventId() + "/deliveries", theirs, null)
                                .status())
                .isEqualTo(404);
    }

    @Test
    void aRedeliveryIsOneExtraAttemptThatDoesNotRestartTheSchedule() {
        Hook h = stubHook("/again");
        EventEnvelope event = accepted(1);
        deliverDue();
        Delivery done = only(event);
        assertThat(done.status()).isEqualTo("SUCCEEDED");

        Response r = redeliver(testKey, done);
        assertThat(r.status()).isEqualTo(202);
        assertThat(r.text("status")).isEqualTo("pending");
        assertThat(
                        jdbc.queryForObject(
                                "SELECT COUNT(*) FROM audit_events WHERE target_id = ?"
                                        + " AND action = 'webhook_delivery.redelivered'"
                                        + " AND actor_type = 'API_KEY'"
                                        + " AND JSON_UNQUOTE(details->'$.endpoint_id') = ?",
                                Integer.class,
                                com.paystream.notification.infrastructure.Binary.bytes(done.id()),
                                h.id()))
                .as("one audit row for the redelivery, naming the endpoint (F13-j)")
                .isEqualTo(1);
        assertThat(deliverDue()).isEqualTo(1);
        assertThat(STUB.received("/again")).hasSize(2);
        assertThat(STUB.received("/again").getLast().headers())
                .containsEntry("paystream-event-id", event.eventId());
        assertThat(STUB.received("/again").getLast().body())
                .isEqualTo(STUB.received("/again").getFirst().body());
        assertThat(only(event).status()).isEqualTo("SUCCEEDED");
        assertThat(attempts(done.id()))
                .extracting(a -> a.attempt() + ":" + a.statusCode())
                .containsExactly("1:200", "2:200");
        assertThat(
                        jdbc.queryForList(
                                "SELECT redelivery FROM webhook_delivery_attempts"
                                        + " WHERE delivery_id = ? ORDER BY attempt",
                                Boolean.class,
                                com.paystream.notification.infrastructure.Binary.bytes(done.id())))
                .containsExactly(false, true);

        // a failed redelivery: DEAD again at once, not 30 s later
        STUB.on("/again", Behaviour.status(500));
        assertThat(redeliver(user("DEVELOPER"), done).status()).isEqualTo(202);
        deliverDue();
        Delivery dead = only(event);
        assertThat(dead.status()).isEqualTo("DEAD");
        assertThat(dead.deadReason()).isEqualTo("redelivery_failed");
        assertThat(dead.attempts()).isEqualTo(3);
        clock.advance(Duration.ofHours(1));
        assertThat(deliverDue()).as("no schedule after a redelivery").isZero();
        assertThat(failingSince(h)).as("a failure is a failure").isNotNull();
    }

    @Test
    void notWhileInProgressNotToADisabledEndpointAndOnlyWithAWriteRole() {
        STUB.on("/rules", Behaviour.status(503));
        Hook h = stubHook("/rules");
        EventEnvelope event = accepted(1);
        Delivery pending = only(event);

        Response busy = redeliver(testKey, pending);
        assertThat(busy.status()).isEqualTo(409);
        assertThat(busy.text("code")).isEqualTo("DELIVERY_IN_PROGRESS");

        assertThat(
                        call(
                                        "PATCH",
                                        "/v1/webhook-endpoints/" + h.id(),
                                        testKey,
                                        Map.of("disabled", true))
                                .status())
                .isEqualTo(200);
        deliverDue(); // DEAD endpoint_disabled, nothing sent
        Delivery dead = only(event);
        assertThat(dead.deadReason()).isEqualTo("endpoint_disabled");
        Response disabled = redeliver(testKey, dead);
        assertThat(disabled.status()).isEqualTo(409);
        assertThat(disabled.text("code")).isEqualTo("ENDPOINT_DISABLED");

        Response viewer = redeliver(user("VIEWER"), dead);
        assertThat(viewer.status()).isEqualTo(403);
        assertThat(viewer.text("code")).isEqualTo("INSUFFICIENT_ROLE");
        assertThat(
                        call("GET", "/v1/webhook-deliveries/" + whd(dead), user("VIEWER"), null)
                                .status())
                .isEqualTo(200);

        // enabled again: the delivery it missed can be sent
        STUB.on("/rules", Behaviour.ok());
        call("PATCH", "/v1/webhook-endpoints/" + h.id(), testKey, Map.of("disabled", false));
        assertThat(redeliver(user("OWNER"), dead).status()).isEqualTo(202);
        deliverDue();
        assertThat(only(event).status()).isEqualTo("SUCCEEDED");
        assertThat(STUB.received("/rules")).hasSize(1);
    }

    @Test
    void anotherMerchantsOrADeletedEndpointsDeliveryIsNotFound() {
        Hook h = stubHook("/hidden");
        EventEnvelope event = accepted(1);
        deliverDue();
        Delivery d = only(event);
        String theirs =
                TestPassports.apiKey(
                        PublicIds.newId(IdPrefix.MERCHANT),
                        PublicIds.newId(IdPrefix.API_KEY),
                        "test");
        assertThat(call("GET", "/v1/webhook-deliveries/" + whd(d), theirs, null).status())
                .isEqualTo(404);
        assertThat(redeliver(theirs, d).status()).isEqualTo(404);
        assertThat(call("GET", "/v1/webhook-deliveries/" + whd(d), liveKey, null).status())
                .isEqualTo(404);
        assertThat(get("/v1/webhook-deliveries/whd_nope").status()).isEqualTo(404);
        assertThat(
                        call("GET", "/v1/webhook-endpoints/" + h.id() + "/deliveries", theirs, null)
                                .status())
                .isEqualTo(404);

        call("DELETE", "/v1/webhook-endpoints/" + h.id(), testKey, null);
        assertThat(get("/v1/webhook-deliveries/" + whd(d)).status()).isEqualTo(404);
        assertThat(redeliver(testKey, d).status()).isEqualTo(404);
    }

    @Test
    void concurrentRedeliveriesMakeOneAttempt() throws Exception {
        stubHook("/race");
        EventEnvelope event = accepted(1);
        deliverDue();
        Delivery d = only(event);
        int n = 6;
        CyclicBarrier start = new CyclicBarrier(n);
        List<CompletableFuture<Integer>> calls = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            calls.add(
                    CompletableFuture.supplyAsync(() -> {
                        try {
                            start.await();
                        } catch (Exception e) {
                            throw new IllegalStateException(e);
                        }
                        return redeliver(testKey, d).status();
                    }));
        }
        List<Integer> statuses = new ArrayList<>();
        for (CompletableFuture<Integer> c : calls) {
            statuses.add(c.get());
        }
        assertThat(statuses).filteredOn(s -> s == 202).hasSize(1);
        assertThat(statuses).filteredOn(s -> s == 409).hasSize(n - 1);
        deliverDue();
        assertThat(STUB.received("/race")).hasSize(2);
    }
}
