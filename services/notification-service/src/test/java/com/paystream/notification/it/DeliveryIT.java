package com.paystream.notification.it;

import static org.assertj.core.api.Assertions.assertThat;

import com.paystream.events.EventEnvelope;
import com.paystream.notification.config.WebhookProperties;
import com.paystream.notification.support.AbstractDeliveryIT;
import com.paystream.notification.support.StubMerchant.Behaviour;
import com.paystream.notification.support.StubMerchant.Received;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Fan-out and delivery end to end (design §2.4–§2.10, exit criteria §9). */
class DeliveryIT extends AbstractDeliveryIT {

    static final JsonMapper JSON = JsonMapper.builder().build();

    @Autowired WebhookProperties props;

    @Test
    void aKafkaEventReachesExactlyTheSubscribedEndpointsSignedWithTheirSecret() {
        Hook all = stubHook("/orders", "*");
        stubHook("/refunds", "refund.succeeded"); // another type
        hook(liveKey, "https://hooks.example.com/live", "*"); // live: a test event never goes there
        String me = merchant;
        newMerchant();
        stubHook("/someone-else", "*"); // another merchant
        merchant = me;

        EventEnvelope event = captured(merchant, false);
        publish(event);
        await("the delivery", () -> !deliveries(event).isEmpty());
        assertThat(deliveries(event))
                .singleElement()
                .satisfies(d -> {
                    assertThat(d.endpointId()).isEqualTo(all.uuid());
                    assertThat(d.status()).isEqualTo("PENDING");
                    assertThat(d.attempts()).isZero();
                });

        long sentAt = clock.instant().getEpochSecond();
        assertThat(deliverDue()).isEqualTo(1);

        assertThat(STUB.received("/refunds")).isEmpty();
        assertThat(STUB.received("/someone-else")).isEmpty();
        List<Received> got = STUB.received("/orders");
        assertThat(got).hasSize(1);
        Received r = got.getFirst();
        byte[] body = storedBody(event);
        assertThat(r.body()).isEqualTo(body); // the bytes rendered once, unchanged
        assertThat(r.headers())
                .containsEntry("paystream-event-id", event.eventId())
                .containsEntry("paystream-event-type", "payment.captured")
                .containsEntry("content-type", "application/json; charset=UTF-8")
                .doesNotContainKey("accept-encoding") // we read 1 KB raw, never decompress
                .containsEntry("user-agent", "Paystream-Webhooks/1.0");
        Signature sig = Signature.parse(r.headers().get("paystream-signature"));
        assertThat(sig.t()).isEqualTo(sentAt);
        assertThat(sig.v1()).containsExactly(expectedV1(all.secret(), sig.t(), body));

        JsonNode json = JSON.readTree(body);
        assertThat(json.path("id").asString()).isEqualTo(event.eventId());
        assertThat(json.path("type").asString()).isEqualTo("payment.captured");
        assertThat(json.path("livemode").asBoolean()).isFalse();
        assertThat(json.path("data").path("object").path("id").asString())
                .isEqualTo(event.aggregateId());
        assertThat(json.toString()).doesNotContain("producer", "correlation_id", "mer_");

        Delivery done = only(event);
        assertThat(done.status()).isEqualTo("SUCCEEDED");
        assertThat(done.attempts()).isEqualTo(1);
        assertThat(attempts(done.id()))
                .singleElement()
                .satisfies(a -> {
                    assertThat(a.statusCode()).isEqualTo(200);
                    assertThat(a.errorKind()).isNull();
                });
        assertThat(failingSince(all)).isNull();
    }

    @Test
    void theSameEventTwiceCreatesOneDelivery() {
        stubHook("/dup");
        EventEnvelope event = accepted(1);
        assertThat(fanOut.accept(event)).isZero(); // the inbox
        assertThat(deliveries(event)).hasSize(1);
    }

    @Test
    void anEventNobodySubscribesToIsNotStored() {
        stubHook("/refunds-only", "refund.succeeded");
        EventEnvelope event = accepted(0);
        assertThat(
                        jdbc.queryForObject(
                                "SELECT COUNT(*) FROM webhook_events WHERE id = ?",
                                Integer.class,
                                com.paystream.notification.infrastructure.Binary.bytes(
                                        eventUuid(event))))
                .isZero();
    }

    /**
     * The exit criterion: an endpoint that always answers 503 is retried on exactly the production
     * schedule, never early, goes DEAD after the last attempt, and is disabled 72 h after its first
     * failure: not before.
     */
    @Test
    void aFailingEndpointFollowsTheScheduleThenGoesDeadThenIsDisabled() {
        STUB.on("/down", Behaviour.status(503));
        Hook h = stubHook("/down");
        Instant t0 = clock.instant();
        EventEnvelope event = accepted(1);

        assertThat(deliverDue()).isEqualTo(1);
        List<Duration> waits = props.retrySchedule();
        assertThat(waits).hasSize(10);
        for (Duration wait : waits) {
            clock.advance(wait.minusSeconds(1));
            assertThat(deliverDue()).as("claimed before due (wait %s)", wait).isZero();
            clock.advance(Duration.ofSeconds(1));
            assertThat(deliverDue()).as("due after %s", wait).isEqualTo(1);
        }

        Delivery dead = only(event);
        assertThat(dead.status()).isEqualTo("DEAD");
        assertThat(dead.deadReason()).isEqualTo("schedule_exhausted");
        assertThat(dead.attempts()).isEqualTo(11);
        assertThat(STUB.received("/down")).hasSize(11);

        List<Attempt> attempts = attempts(dead.id());
        assertThat(attempts)
                .hasSize(11)
                .allSatisfy(a -> {
                    assertThat(a.statusCode()).isEqualTo(503);
                    assertThat(a.errorKind()).isEqualTo("http_status");
                });
        assertThat(attempts.getFirst().startedAt()).isEqualTo(t0);
        for (int i = 1; i < attempts.size(); i++) {
            assertThat(
                            Duration.between(
                                    attempts.get(i - 1).startedAt(), attempts.get(i).startedAt()))
                    .as("wait before attempt %d", i + 1)
                    .isEqualTo(waits.get(i - 1));
        }
        assertThat(Duration.between(t0, attempts.getLast().startedAt()))
                .isEqualTo(Duration.ofHours(70).plusMinutes(42).plusSeconds(30));

        // failing since the first attempt; still enabled until 72 h have passed
        assertThat(failingSince(h)).isEqualTo(t0);
        clock.set(t0.plus(props.disableAfter()).minusSeconds(1));
        deliverDue();
        assertThat(endpointRow(h)).containsEntry("status", "ENABLED");
        clock.set(t0.plus(props.disableAfter()));
        deliverDue();
        assertThat(endpointRow(h))
                .containsEntry("status", "DISABLED")
                .containsEntry("disabled_reason", "FAILING");
        assertThat(call("GET", "/v1/webhook-endpoints/" + h.id(), testKey, null).text("status"))
                .isEqualTo("disabled");
    }

    @Test
    void oneSuccessStopsTheAutoDisableClock() {
        STUB.on("/flaky", Behaviour.status(500));
        Hook h = stubHook("/flaky");
        Instant t0 = clock.instant();
        EventEnvelope event = accepted(1);

        deliverDue();
        assertThat(failingSince(h)).isEqualTo(t0);
        clock.advance(Duration.ofSeconds(30));
        deliverDue();
        assertThat(failingSince(h)).as("the first failure starts the clock").isEqualTo(t0);

        STUB.on("/flaky", Behaviour.ok());
        clock.advance(Duration.ofMinutes(2));
        deliverDue();
        assertThat(only(event).status()).isEqualTo("SUCCEEDED");
        assertThat(attempts(only(event).id()))
                .extracting(Attempt::statusCode)
                .containsExactly(500, 500, 200);
        assertThat(failingSince(h)).isNull();
    }

    @Test
    void aRedirectIsAFailureAndIsNotFollowed() {
        STUB.on("/moved", Behaviour.redirect(STUB.url("localhost", "/target")));
        stubHook("/moved");
        EventEnvelope event = accepted(1);
        deliverDue();
        assertThat(STUB.received("/target")).isEmpty();
        Delivery d = only(event);
        assertThat(d.status()).isEqualTo("PENDING");
        assertThat(attempts(d.id()))
                .singleElement()
                .satisfies(a -> {
                    assertThat(a.statusCode()).isEqualTo(301);
                    assertThat(a.errorKind()).isEqualTo("http_status");
                });
    }

    /** DNS rebinding (P10-3): public when registered, private when sent → nothing is sent. */
    @Test
    void aHostThatNowResolvesToAPrivateAddressIsNotContacted() {
        Hook h = hook(testKey, "https://hooks.example.com/rebind", "*");
        EventEnvelope event = accepted(1);
        DNS.put("hooks.example.com", "127.0.0.1");

        deliverDue();
        Delivery d = only(event);
        assertThat(d.status()).isEqualTo("PENDING");
        assertThat(attempts(d.id()))
                .singleElement()
                .satisfies(a -> {
                    assertThat(a.statusCode()).isNull();
                    assertThat(a.errorKind()).isEqualTo("blocked_address");
                });
        assertThat(failingSince(h)).isNotNull();
    }

    @Test
    void aSlowEndpointTimesOut() {
        STUB.on("/slow", Behaviour.slow(3_000)); // > http.timeout (2 s in tests)
        stubHook("/slow");
        EventEnvelope event = accepted(1);
        long start = System.nanoTime();
        deliverDue();
        assertThat(Duration.ofNanos(System.nanoTime() - start))
                .isLessThan(Duration.ofMillis(2_900));
        assertThat(attempts(only(event).id()))
                .singleElement()
                .satisfies(a -> {
                    assertThat(a.statusCode()).isNull();
                    assertThat(a.errorKind()).isEqualTo("timeout");
                });
    }

    @Test
    void duringARotationBothSecretsSignThenOnlyTheNewOne() {
        Hook h = stubHook("/rotating");
        Response rotated =
                call(
                        "POST",
                        "/v1/webhook-endpoints/" + h.id() + "/rotate-secret",
                        testKey,
                        Map.of("expire_previous_in", "PT2H"));
        assertThat(rotated.status()).isEqualTo(200);
        String next = rotated.text("secret");

        EventEnvelope during = accepted(1);
        deliverDue();
        Received r = STUB.received("/rotating").getFirst();
        Signature sig = Signature.parse(r.headers().get("paystream-signature"));
        assertThat(sig.v1())
                .containsExactly(
                        expectedV1(next, sig.t(), storedBody(during)),
                        expectedV1(h.secret(), sig.t(), storedBody(during)));

        clock.advance(Duration.ofHours(2).plusSeconds(1));
        STUB.reset();
        EventEnvelope after = accepted(1);
        deliverDue();
        Received r2 = STUB.received("/rotating").getFirst();
        Signature sig2 = Signature.parse(r2.headers().get("paystream-signature"));
        assertThat(sig2.v1()).containsExactly(expectedV1(next, sig2.t(), storedBody(after)));
    }

    @Test
    void aDisabledOrDeletedEndpointGetsNothingAndItsDeliveryIsDead() {
        Hook disabled = stubHook("/disabled");
        Hook deleted = stubHook("/deleted");
        EventEnvelope event = accepted(2);
        assertThat(
                        call(
                                        "PATCH",
                                        "/v1/webhook-endpoints/" + disabled.id(),
                                        testKey,
                                        Map.of("disabled", true))
                                .status())
                .isEqualTo(200);
        assertThat(call("DELETE", "/v1/webhook-endpoints/" + deleted.id(), testKey, null).status())
                .isIn(200, 204);

        deliverDue();
        assertThat(STUB.received("/disabled")).isEmpty();
        assertThat(STUB.received("/deleted")).isEmpty();
        assertThat(deliveries(event))
                .extracting(Delivery::status, Delivery::deadReason)
                .containsExactlyInAnyOrder(
                        org.assertj.core.groups.Tuple.tuple("DEAD", "endpoint_disabled"),
                        org.assertj.core.groups.Tuple.tuple("DEAD", "endpoint_deleted"));
        for (Delivery d : deliveries(event)) {
            assertThat(attempts(d.id()))
                    .singleElement()
                    .satisfies(a -> assertThat(a.errorKind()).isEqualTo(d.deadReason()));
        }
        assertThat(failingSince(disabled)).isNull(); // not the merchant's endpoint failing
    }

    /**
     * Per-host concurrency (§2.8): 7 deliveries to one slow host, 5 at a time; the other 2 are
     * given back without spending an attempt. Another host isn't held up.
     */
    @Test
    void oneSlowHostCannotTakeMoreThanItsShare() {
        stubHook("/busy");
        List<EventEnvelope> events = new java.util.ArrayList<>();
        for (int i = 0; i < 7; i++) {
            events.add(accepted(1));
        }
        newMerchant();
        hook(testKey, STUB.url("127.0.0.1", "/quiet"), "*");
        EventEnvelope other = accepted(1);
        STUB.on("/busy", Behaviour.slow(1_000)); // (newMerchant() resets the stub)

        assertThat(deliverDue()).isEqualTo(8);
        assertThat(STUB.received("/busy")).hasSize(props.http().perHost());
        assertThat(STUB.received("/quiet")).hasSize(1);
        assertThat(only(other).status()).isEqualTo("SUCCEEDED");
        List<Delivery> busy = events.stream().map(this::only).toList();
        assertThat(busy).filteredOn(d -> d.status().equals("SUCCEEDED")).hasSize(5);
        assertThat(busy)
                .filteredOn(d -> d.status().equals("PENDING"))
                .hasSize(2)
                .allSatisfy(d -> {
                    assertThat(d.attempts()).as("no attempt spent").isZero();
                    assertThat(attempts(d.id())).isEmpty();
                });

        assertThat(deliverDue()).isEqualTo(2);
        assertThat(STUB.received("/busy")).hasSize(7);
    }
}
