package com.paystream.notification.audit;

import com.paystream.common.id.UuidV7;
import com.paystream.notification.infrastructure.Binary;
import com.paystream.security.Caller;
import com.paystream.web.RequestIdFilter;
import java.sql.Timestamp;
import java.time.Clock;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;

/**
 * Records who changed a webhook endpoint (Phase 13 §2.10, G6). {@code Propagation.MANDATORY}: the
 * row is written in the transaction of the change it describes, or not at all; calling this without
 * a transaction is an error, never a separate commit.
 *
 * <p>The actor comes from the passport the gateway signed ({@link Caller}): a user or an API key,
 * never a value from the request body. {@code details} carries field names and non-secret values; a
 * signing secret never goes in (checked by {@code EndpointAuditIT}).
 */
@Component
public class AuditLog {

    /** What happened. The name is what lands in the {@code action} column. */
    public enum Action {
        ENDPOINT_CREATED("webhook_endpoint.created", Target.WEBHOOK_ENDPOINT),
        ENDPOINT_UPDATED("webhook_endpoint.updated", Target.WEBHOOK_ENDPOINT),
        ENDPOINT_DELETED("webhook_endpoint.deleted", Target.WEBHOOK_ENDPOINT),
        ENDPOINT_SECRET_ROTATED("webhook_endpoint.secret_rotated", Target.WEBHOOK_ENDPOINT),
        DELIVERY_REDELIVERED("webhook_delivery.redelivered", Target.WEBHOOK_DELIVERY);

        final String value;
        final Target target;

        Action(String value, Target target) {
            this.value = value;
            this.target = target;
        }

        public String value() {
            return value;
        }
    }

    enum Target {
        WEBHOOK_ENDPOINT("webhook_endpoint"),
        WEBHOOK_DELIVERY("webhook_delivery");

        final String value;

        Target(String value) {
            this.value = value;
        }
    }

    /**
     * The URL as the audit log keeps it: without the query string. Merchants sometimes put a token
     * in the query ({@code ?key=...}); the audit log must not become a place where it is kept.
     * Userinfo and fragments are refused by {@code UrlPolicy}, so scheme, host, port and path are
     * all that's left.
     */
    public static String urlForAudit(String url) {
        if (url == null) {
            return null;
        }
        int cut = url.indexOf('?');
        return cut < 0 ? url : url.substring(0, cut) + "?[query omitted]";
    }

    private final JdbcTemplate jdbc;
    private final Clock clock;
    private final JsonMapper json = JsonMapper.builder().build();

    public AuditLog(JdbcTemplate jdbc, Clock clock) {
        this.jdbc = jdbc;
        this.clock = clock;
    }

    /**
     * @param details non-secret facts about the change; empty or null for none
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void record(
            Caller caller, boolean livemode, Action action, UUID targetId, Map<String, ?> details) {
        if (!caller.isUser() && !caller.isApiKey()) {
            throw new IllegalArgumentException("only a user or an API key changes endpoints");
        }
        jdbc.update(
                "INSERT INTO audit_events (id, merchant_id, livemode, actor_type, actor_id, action,"
                        + " target_type, target_id, details, client_ip, request_id, created_at)"
                        + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                Binary.bytes(UuidV7.next()),
                Binary.bytes(caller.merchantId()),
                livemode,
                caller.isUser() ? "USER" : "API_KEY",
                Binary.bytes(caller.subjectId()),
                action.value,
                action.target.value,
                Binary.bytes(targetId),
                details == null || details.isEmpty() ? null : json.writeValueAsString(details),
                caller.clientIp(),
                RequestIdFilter.current(),
                Timestamp.from(clock.instant()));
    }
}
