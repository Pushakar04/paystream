package com.paystream.merchant.application;

import com.paystream.merchant.domain.AuditEvent;
import com.paystream.merchant.infrastructure.AuditEventRepository;
import com.paystream.merchant.security.Caller;
import com.paystream.web.RequestIdFilter;
import java.time.Clock;
import java.util.Map;
import java.util.UUID;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import tools.jackson.databind.ObjectMapper;

/**
 * Writes audit events. {@code Propagation.MANDATORY} makes it impossible to record an event outside
 * the transaction of the action it describes: calling it without one is an error, not a silent
 * separate commit.
 */
@Component
public class AuditLog {

    private final AuditEventRepository repository;
    private final ObjectMapper objectMapper;
    private final Clock clock;

    public AuditLog(AuditEventRepository repository, ObjectMapper objectMapper, Clock clock) {
        this.repository = repository;
        this.objectMapper = objectMapper;
        this.clock = clock;
    }

    /** Who did it. */
    public record Actor(AuditEvent.ActorType type, UUID id) {
        public static Actor user(UUID userId) {
            return new Actor(AuditEvent.ActorType.USER, userId);
        }
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void record(
            UUID merchantId,
            Actor actor,
            AuditEvent.Action action,
            String targetType,
            UUID targetId,
            Map<String, ?> details) {
        repository.save(
                new AuditEvent(
                        merchantId,
                        actor.type(),
                        actor.id(),
                        action,
                        targetType,
                        targetId,
                        clientIp(),
                        RequestIdFilter.current(),
                        details == null || details.isEmpty()
                                ? null
                                : objectMapper.writeValueAsString(details),
                        clock.instant()));
    }

    /**
     * The client IP from the gateway-signed passport ({@code cip}), so behind the gateway the audit
     * log shows the real client, not the gateway. Without a passport (direct calls in tests/local
     * runs) it falls back to the TCP peer. A plain {@code X-Forwarded-For} header is never trusted:
     * anyone can send one.
     */
    private static String clientIp() {
        if (SecurityContextHolder.getContext().getAuthentication() != null
                && SecurityContextHolder.getContext().getAuthentication().getPrincipal()
                        instanceof Caller caller
                && caller.clientIp() != null) {
            return caller.clientIp();
        }
        if (RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes a) {
            return a.getRequest().getRemoteAddr();
        }
        return null;
    }
}
