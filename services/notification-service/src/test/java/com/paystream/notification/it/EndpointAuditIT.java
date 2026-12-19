package com.paystream.notification.it;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.paystream.common.apikey.ApiKeyMode;
import com.paystream.common.id.IdPrefix;
import com.paystream.common.id.PublicIds;
import com.paystream.notification.audit.AuditLog;
import com.paystream.notification.endpoint.EndpointService;
import com.paystream.notification.endpoint.EndpointService.NewEndpoint;
import com.paystream.notification.infrastructure.Binary;
import com.paystream.notification.support.AbstractNotificationIT;
import com.paystream.security.Caller;
import com.paystream.test.passport.TestPassports;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Every change to a webhook endpoint leaves one audit row, written in the same transaction, with
 * the actor from the passport and no secret in it (Phase 13 §2.10, F13-j).
 */
class EndpointAuditIT extends AbstractNotificationIT {

    static final String PATH = "/v1/webhook-endpoints";

    @Autowired EndpointService endpoints;
    @Autowired AuditLog audit;
    @Autowired TransactionTemplate tx;

    String merchant;
    String keyId;
    String userId;
    String apiKey;
    String admin;

    @BeforeEach
    void newMerchant() {
        merchant = PublicIds.newId(IdPrefix.MERCHANT);
        keyId = PublicIds.newId(IdPrefix.API_KEY);
        userId = PublicIds.newId(IdPrefix.MERCHANT_USER);
        apiKey = TestPassports.apiKey(merchant, keyId, "test");
        admin = TestPassports.user(merchant, userId, "ADMIN");
    }

    record Row(
            String action,
            String actorType,
            UUID actorId,
            String targetType,
            UUID targetId,
            boolean livemode,
            String details,
            String requestId) {}

    List<Row> rows() {
        return jdbc.query(
                "SELECT action, actor_type, actor_id, target_type, target_id, livemode,"
                        + " CAST(details AS CHAR) AS details, request_id"
                        + " FROM audit_events WHERE merchant_id = ? ORDER BY id",
                (rs, i) ->
                        new Row(
                                rs.getString("action"),
                                rs.getString("actor_type"),
                                Binary.uuid(rs.getBytes("actor_id")),
                                rs.getString("target_type"),
                                Binary.uuid(rs.getBytes("target_id")),
                                rs.getBoolean("livemode"),
                                rs.getString("details"),
                                rs.getString("request_id")),
                Binary.bytes(decode(IdPrefix.MERCHANT, merchant)));
    }

    static UUID decode(IdPrefix prefix, String id) {
        try {
            return PublicIds.decode(prefix, id);
        } catch (Exception e) {
            throw new IllegalArgumentException(e);
        }
    }

    @Test
    void eachChangeIsOneRowNamingWhoDidIt() {
        Response created =
                call(
                        "POST",
                        PATH,
                        apiKey,
                        Map.of(
                                "url",
                                "https://hooks.example.com/in?token=s3cr3t-in-the-query",
                                "enabled_events",
                                List.of("payment.captured")));
        assertThat(created.status()).isEqualTo(201);
        String id = created.text("id");
        UUID endpointId = decode(IdPrefix.WEBHOOK_ENDPOINT, id);
        String firstSecret = created.text("secret");

        assertThat(
                        call(
                                        "PATCH",
                                        PATH + "/" + id,
                                        admin,
                                        Map.of(
                                                "url",
                                                "https://other.example.com/moved",
                                                "disabled",
                                                true))
                                .status())
                .isEqualTo(200);
        Response rotated = call("POST", PATH + "/" + id + "/rotate-secret", admin, Map.of());
        assertThat(rotated.status()).isEqualTo(200);
        assertThat(call("DELETE", PATH + "/" + id, apiKey, null).status()).isEqualTo(204);

        List<Row> rows = rows();
        assertThat(rows)
                .extracting(Row::action)
                .containsExactly(
                        "webhook_endpoint.created",
                        "webhook_endpoint.updated",
                        "webhook_endpoint.secret_rotated",
                        "webhook_endpoint.deleted");
        assertThat(rows)
                .allSatisfy(r -> {
                    assertThat(r.targetType()).isEqualTo("webhook_endpoint");
                    assertThat(r.targetId()).isEqualTo(endpointId);
                    assertThat(r.livemode()).isFalse();
                    assertThat(r.requestId()).startsWith("req_");
                });
        assertThat(rows)
                .extracting(r -> r.actorType() + ":" + r.actorId())
                .containsExactly(
                        "API_KEY:" + decode(IdPrefix.API_KEY, keyId),
                        "USER:" + decode(IdPrefix.MERCHANT_USER, userId),
                        "USER:" + decode(IdPrefix.MERCHANT_USER, userId),
                        "API_KEY:" + decode(IdPrefix.API_KEY, keyId));

        assertThat(rows.get(0).details())
                .contains("https://hooks.example.com/in?[query omitted]")
                .contains("payment.captured")
                .doesNotContain("s3cr3t-in-the-query");
        assertThat(rows.get(1).details())
                .contains("https://other.example.com/moved")
                .contains("\"status\": \"DISABLED\"")
                .doesNotContain("enabled_events");
        assertThat(rows.get(2).details())
                .contains("\"expire_previous_in_seconds\": 86400")
                .contains("\"replaced_a_rotation\": false");
        assertThat(rows.get(3).details()).isNull();

        String all = rows.toString();
        assertThat(all)
                .doesNotContain("whsec_")
                .doesNotContain(firstSecret.substring(6))
                .doesNotContain(rotated.text("secret").substring(6));
    }

    @Test
    void aChangeThatFailsLeavesNoRow() {
        // refused by a rule before anything is written
        assertThat(
                        call(
                                        "POST",
                                        PATH,
                                        apiKey,
                                        Map.of(
                                                "url",
                                                "https://internal.example.com/x",
                                                "enabled_events",
                                                List.of("*")))
                                .status())
                .isEqualTo(422);
        // a role that may read but not write
        String viewer =
                TestPassports.user(merchant, PublicIds.newId(IdPrefix.MERCHANT_USER), "VIEWER");
        assertThat(
                        call(
                                        "POST",
                                        PATH,
                                        viewer,
                                        Map.of(
                                                "url",
                                                "https://hooks.example.com/x",
                                                "enabled_events",
                                                List.of("*")))
                                .status())
                .isEqualTo(403);
        assertThat(rows()).isEmpty();
    }

    @Test
    void aRolledBackChangeLeavesNeitherTheChangeNorItsRow() {
        Caller caller =
                new Caller(
                        Caller.Type.API_KEY,
                        decode(IdPrefix.API_KEY, keyId),
                        decode(IdPrefix.MERCHANT, merchant),
                        null,
                        ApiKeyMode.TEST,
                        "203.0.113.9");
        UUID[] created = new UUID[1];
        assertThatThrownBy(() ->
                        tx.executeWithoutResult(status -> {
                            created[0] =
                                    endpoints
                                            .create(
                                                    caller,
                                                    new NewEndpoint(
                                                            "https://hooks.example.com/rb",
                                                            null,
                                                            List.of("*"),
                                                            null))
                                            .endpoint()
                                            .id();
                            // the audit row exists inside the transaction...
                            assertThat(rows()).hasSize(1);
                            throw new IllegalStateException("boom after the write");
                        }))
                .hasMessage("boom after the write");
        // ...and is gone with the change it described
        assertThat(rows()).isEmpty();
        assertThat(
                        jdbc.queryForObject(
                                "SELECT COUNT(*) FROM webhook_endpoints WHERE id = ?",
                                Integer.class,
                                Binary.bytes(created[0])))
                .isZero();
    }

    @Test
    void anAuditRowCannotBeWrittenOutsideATransaction() {
        Caller caller =
                new Caller(
                        Caller.Type.USER,
                        decode(IdPrefix.MERCHANT_USER, userId),
                        decode(IdPrefix.MERCHANT, merchant),
                        "ADMIN",
                        null,
                        null);
        assertThatThrownBy(() ->
                        audit.record(
                                caller,
                                false,
                                AuditLog.Action.ENDPOINT_DELETED,
                                UUID.randomUUID(),
                                null))
                .isInstanceOf(IllegalTransactionStateException.class);
        assertThat(rows()).isEmpty();
    }

    @Test
    void theClientIpComesFromThePassport() {
        String passport =
                TestPassports.builder()
                        .sub(keyId)
                        .typ("API_KEY")
                        .mer(merchant)
                        .mode("test")
                        .cip("198.51.100.23")
                        .sign();
        assertThat(
                        call(
                                        "POST",
                                        PATH,
                                        passport,
                                        Map.of(
                                                "url",
                                                "https://hooks.example.com/ip",
                                                "enabled_events",
                                                List.of("*")))
                                .status())
                .isEqualTo(201);
        assertThat(
                        jdbc.queryForObject(
                                "SELECT client_ip FROM audit_events WHERE merchant_id = ?",
                                String.class,
                                Binary.bytes(decode(IdPrefix.MERCHANT, merchant))))
                .isEqualTo("198.51.100.23");
    }
}
