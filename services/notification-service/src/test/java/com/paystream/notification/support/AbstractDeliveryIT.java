package com.paystream.notification.support;

import static org.assertj.core.api.Assertions.assertThat;

import com.paystream.common.id.IdPrefix;
import com.paystream.common.id.PublicIds;
import com.paystream.events.EventEnvelope;
import com.paystream.notification.event.FanOut;
import com.paystream.notification.infrastructure.Binary;
import com.paystream.test.passport.TestPassports;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;

/** Delivery tests: a stub merchant, a fresh merchant per test, and readers for the three tables. */
public abstract class AbstractDeliveryIT extends AbstractNotificationIT {

    protected static final StubMerchant STUB = new StubMerchant();

    @Autowired protected FanOut fanOut;

    protected String merchant;
    protected String testKey;
    protected String liveKey;

    @BeforeEach
    protected void newMerchant() {
        STUB.reset();
        merchant = PublicIds.newId(IdPrefix.MERCHANT);
        testKey = TestPassports.apiKey(merchant, PublicIds.newId(IdPrefix.API_KEY), "test");
        liveKey = TestPassports.apiKey(merchant, PublicIds.newId(IdPrefix.API_KEY), "live");
    }

    public record Hook(String id, UUID uuid, String secret) {}

    public record Delivery(
            UUID id,
            UUID endpointId,
            String status,
            int attempts,
            Instant nextAttemptAt,
            String deadReason) {}

    public record Attempt(int attempt, Instant startedAt, Integer statusCode, String errorKind) {}

    protected Hook hook(String passport, String url, String... events) {
        Response r =
                call(
                        "POST",
                        "/v1/webhook-endpoints",
                        passport,
                        Map.of("url", url, "enabled_events", List.of(events)));
        assertThat(r.status()).as(r.body().toString()).isEqualTo(201);
        String id = r.text("id");
        return new Hook(id, PublicIds.decode(IdPrefix.WEBHOOK_ENDPOINT, id), r.text("secret"));
    }

    /** A test-mode endpoint on the stub (the local exception: test mode only). */
    protected Hook stubHook(String path, String... events) {
        return hook(
                testKey,
                STUB.url("localhost", path),
                events.length == 0 ? new String[] {"*"} : events);
    }

    protected EventEnvelope accepted(int expectedDeliveries) {
        EventEnvelope e = captured(merchant, false);
        assertThat(fanOut.accept(e)).isEqualTo(expectedDeliveries);
        return e;
    }

    protected static UUID eventUuid(EventEnvelope e) {
        return PublicIds.decode(IdPrefix.EVENT, e.eventId());
    }

    protected List<Delivery> deliveries(EventEnvelope e) {
        return jdbc.query(
                "SELECT id, endpoint_id, status, attempts, next_attempt_at, dead_reason"
                        + " FROM webhook_deliveries WHERE event_id = ? ORDER BY id",
                (rs, i) -> {
                    Timestamp next = rs.getTimestamp("next_attempt_at");
                    return new Delivery(
                            Binary.uuid(rs.getBytes("id")),
                            Binary.uuid(rs.getBytes("endpoint_id")),
                            rs.getString("status"),
                            rs.getInt("attempts"),
                            next == null ? null : next.toInstant(),
                            rs.getString("dead_reason"));
                },
                Binary.bytes(eventUuid(e)));
    }

    protected Delivery only(EventEnvelope e) {
        List<Delivery> all = deliveries(e);
        assertThat(all).hasSize(1);
        return all.getFirst();
    }

    protected List<Attempt> attempts(UUID deliveryId) {
        return jdbc.query(
                "SELECT attempt, started_at, status_code, error_kind"
                        + " FROM webhook_delivery_attempts WHERE delivery_id = ? ORDER BY attempt",
                (rs, i) ->
                        new Attempt(
                                rs.getInt("attempt"),
                                rs.getTimestamp("started_at").toInstant(),
                                rs.getObject("status_code", Integer.class),
                                rs.getString("error_kind")),
                Binary.bytes(deliveryId));
    }

    protected byte[] storedBody(EventEnvelope e) {
        return jdbc.queryForObject(
                "SELECT body FROM webhook_events WHERE id = ?",
                byte[].class,
                Binary.bytes(eventUuid(e)));
    }

    protected Map<String, Object> endpointRow(Hook h) {
        return jdbc.queryForMap(
                "SELECT status, disabled_reason, failing_since FROM webhook_endpoints WHERE id = ?",
                Binary.bytes(h.uuid()));
    }

    protected Instant failingSince(Hook h) {
        Object v = endpointRow(h).get("failing_since");
        return v == null ? null : toInstant(v);
    }

    private static Instant toInstant(Object v) {
        return v instanceof java.time.LocalDateTime l
                ? l.toInstant(java.time.ZoneOffset.UTC)
                : ((Timestamp) v).toInstant();
    }

    /** The parsed signature header: the timestamp and every v1 value. */
    public record Signature(long t, List<String> v1) {
        public static Signature parse(String header) {
            long t = -1;
            List<String> v1 = new ArrayList<>();
            for (String part : header.split(",")) {
                String[] kv = part.split("=", 2);
                switch (kv[0]) {
                    case "t" -> t = Long.parseLong(kv[1]);
                    case "v1" -> v1.add(kv[1]);
                    default -> throw new AssertionError("unexpected part " + part);
                }
            }
            return new Signature(t, v1);
        }
    }

    /**
     * What a merchant computes: hex HMAC-SHA256(secret, t + "." + raw body). Independent of Signer.
     */
    protected static String expectedV1(String secret, long t, byte[] body) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            mac.update((t + ".").getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(mac.doFinal(body));
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }
}
