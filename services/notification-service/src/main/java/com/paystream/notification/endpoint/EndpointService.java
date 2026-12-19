package com.paystream.notification.endpoint;

import com.paystream.common.apikey.ApiKeyMode;
import com.paystream.common.error.ErrorCode;
import com.paystream.common.error.PaystreamException;
import com.paystream.common.id.UuidV7;
import com.paystream.notification.audit.AuditLog;
import com.paystream.notification.audit.AuditLog.Action;
import com.paystream.notification.config.WebhookProperties;
import com.paystream.notification.endpoint.Endpoint.DisabledReason;
import com.paystream.notification.endpoint.Endpoint.Status;
import com.paystream.notification.infrastructure.Binary;
import com.paystream.notification.infrastructure.EndpointStore;
import com.paystream.notification.secret.SecretCipher;
import com.paystream.notification.secret.Secrets;
import com.paystream.security.Caller;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * The rules for managing webhook endpoints (design §2.9–2.11). Controllers only map HTTP.
 *
 * <ul>
 *   <li>Every row is scoped by the caller's merchant: another merchant's id is 404, not 403.
 *   <li>An API key works in its own mode only; a mode it can't see is also 404.
 *   <li>Writes: API keys, and users with OWNER, ADMIN or DEVELOPER. Reads: any role.
 *   <li>Every write leaves one audit row, in its own transaction (Phase 13 §2.10): a write that
 *       fails or rolls back leaves none.
 * </ul>
 */
@Service
public class EndpointService {

    /** A secret shown once: on create and on rotate. */
    public record WithSecret(Endpoint endpoint, String secret) {}

    public record NewEndpoint(
            String url, String description, List<String> enabledEvents, Boolean livemode) {}

    /** {@code null} fields are left unchanged; an empty description clears it. */
    public record Changes(
            String url, String description, List<String> enabledEvents, Boolean disabled) {}

    static final Duration DEFAULT_OVERLAP = Duration.ofHours(24);

    private final EndpointStore store;
    private final UrlPolicy urls;
    private final SecretCipher cipher;
    private final WebhookProperties props;
    private final AuditLog audit;
    private final Clock clock;

    public EndpointService(
            EndpointStore store,
            UrlPolicy urls,
            SecretCipher cipher,
            WebhookProperties props,
            AuditLog audit,
            Clock clock) {
        this.store = store;
        this.urls = urls;
        this.cipher = cipher;
        this.props = props;
        this.audit = audit;
        this.clock = clock;
    }

    @Transactional
    public WithSecret create(Caller caller, NewEndpoint request) {
        requireWrite(caller);
        boolean livemode = modeFor(caller, request.livemode());
        String url = urls.check(request.url(), livemode);
        List<String> events = EventTypes.normalize(request.enabledEvents());
        if (store.countNotDeleted(caller.merchantId(), livemode) >= props.maxEndpoints()) {
            throw new PaystreamException(
                    ErrorCode.ENDPOINT_LIMIT_REACHED,
                    "At most " + props.maxEndpoints() + " endpoints per mode; delete one first.");
        }
        Instant now = clock.instant();
        UUID id = UuidV7.next();
        String secret = Secrets.generate();
        Endpoint endpoint =
                new Endpoint(
                        id,
                        caller.merchantId(),
                        livemode,
                        url,
                        blankToNull(request.description()),
                        events,
                        Status.ENABLED,
                        null,
                        cipher.encrypt(secret, Binary.bytes(id)),
                        cipher.keyId(),
                        null,
                        null,
                        null,
                        null,
                        now,
                        now,
                        0);
        store.insert(endpoint);
        audit.record(
                caller,
                livemode,
                Action.ENDPOINT_CREATED,
                id,
                Map.of("url", AuditLog.urlForAudit(url), "enabled_events", events));
        return new WithSecret(endpoint, secret);
    }

    /**
     * @param livemode for users: an optional filter (null = both modes); for API keys: must be null
     *     or the key's own mode
     */
    @Transactional(readOnly = true)
    public List<Endpoint> list(Caller caller, Boolean livemode) {
        requireRead(caller);
        // Not a ternary: `cond ? boolean : Boolean` unboxes the Boolean, and null would throw.
        Boolean mode = livemode;
        if (caller.isApiKey()) {
            mode = modeFor(caller, livemode);
        }
        return store.list(caller.merchantId(), mode);
    }

    @Transactional(readOnly = true)
    public Endpoint get(Caller caller, UUID id) {
        requireRead(caller);
        return visible(caller, id);
    }

    @Transactional
    public Endpoint update(Caller caller, UUID id, Changes changes) {
        requireWrite(caller);
        Endpoint current = visible(caller, id);
        String url =
                changes.url() == null
                        ? current.url()
                        : urls.check(changes.url(), current.livemode());
        String description =
                changes.description() == null
                        ? current.description()
                        : blankToNull(changes.description());
        List<String> events =
                changes.enabledEvents() == null
                        ? current.enabledEvents()
                        : EventTypes.normalize(changes.enabledEvents());
        Status status = current.status();
        DisabledReason reason = current.disabledReason();
        boolean reEnable = Boolean.FALSE.equals(changes.disabled());
        if (Boolean.TRUE.equals(changes.disabled())) {
            status = Status.DISABLED;
            reason = DisabledReason.MANUAL;
        } else if (reEnable) {
            status = Status.ENABLED;
            reason = null;
        }
        Endpoint next = current.with(url, description, events, status, reason, clock.instant());
        // re-enabling is a fresh start: disable-after of failures again before auto-disable
        save(next, reEnable);
        audit.record(
                caller, current.livemode(), Action.ENDPOINT_UPDATED, id, changed(current, next));
        return reread(caller, id);
    }

    /** Status DELETED: the row stays, because deliveries (10b) refer to it. */
    @Transactional
    public void delete(Caller caller, UUID id) {
        requireWrite(caller);
        Endpoint current = visible(caller, id);
        save(
                current.with(
                        current.url(),
                        current.description(),
                        current.enabledEvents(),
                        Status.DELETED,
                        null,
                        clock.instant()),
                false);
        audit.record(caller, current.livemode(), Action.ENDPOINT_DELETED, id, null);
    }

    /**
     * A new secret; the current one keeps signing for {@code overlap} (0 to the configured maximum,
     * default 24 h) so the merchant can deploy the new one without failed verifications. A rotation
     * during a rotation drops the oldest secret: at most two secrets sign at any time.
     *
     * @param overlap null for the default
     */
    @Transactional
    public WithSecret rotate(Caller caller, UUID id, Duration overlap) {
        requireWrite(caller);
        Duration keep = overlap == null ? DEFAULT_OVERLAP : overlap;
        if (keep.isNegative() || keep.compareTo(props.maxRotationOverlap()) > 0) {
            throw new PaystreamException(
                    ErrorCode.VALIDATION_FAILED,
                    "expire_previous_in must be between PT0S and "
                            + props.maxRotationOverlap()
                            + ".");
        }
        Endpoint current = visible(caller, id);
        Instant now = clock.instant();
        String secret = Secrets.generate();
        byte[] ciphertext = cipher.encrypt(secret, Binary.bytes(id));
        Endpoint next =
                keep.isZero()
                        ? current.withSecrets(ciphertext, cipher.keyId(), null, null, null, now)
                        : current.withSecrets(
                                ciphertext,
                                cipher.keyId(),
                                current.secretCiphertext(),
                                current.secretKeyId(),
                                now.plus(keep),
                                now);
        save(next, false);
        audit.record(
                caller,
                current.livemode(),
                Action.ENDPOINT_SECRET_ROTATED,
                id,
                Map.of(
                        "expire_previous_in_seconds",
                        keep.toSeconds(),
                        "replaced_a_rotation",
                        current.previousCiphertext() != null));
        return new WithSecret(reread(caller, id), secret);
    }

    /** What a PATCH changed: the new values of the fields that differ, nothing secret. */
    static Map<String, Object> changed(Endpoint before, Endpoint after) {
        Map<String, Object> d = new LinkedHashMap<>();
        if (!before.url().equals(after.url())) {
            d.put("url", AuditLog.urlForAudit(after.url()));
        }
        if (!java.util.Objects.equals(before.description(), after.description())) {
            d.put("description_changed", true);
        }
        if (!before.enabledEvents().equals(after.enabledEvents())) {
            d.put("enabled_events", after.enabledEvents());
        }
        if (before.status() != after.status()) {
            d.put("status", after.status().name());
        }
        return d;
    }

    // --- rules -----------------------------------------------------------------------------

    private static void requireRead(Caller caller) {
        Access.requireRead(caller);
    }

    private static void requireWrite(Caller caller) {
        Access.requireWrite(caller, "Managing webhook endpoints");
    }

    /** API key: its own mode (a different {@code livemode} is a mismatch). User: must say. */
    private static boolean modeFor(Caller caller, Boolean requested) {
        if (caller.isApiKey()) {
            boolean keyLive = caller.mode() == ApiKeyMode.LIVE;
            if (requested != null && requested != keyLive) {
                throw new PaystreamException(
                        ErrorCode.MODE_MISMATCH,
                        "A " + caller.mode().lower() + " key works with livemode=" + keyLive + ".");
            }
            return keyLive;
        }
        if (requested == null) {
            throw new PaystreamException(
                    ErrorCode.VALIDATION_FAILED, "livemode is required (true or false).");
        }
        return requested;
    }

    /** 404 for: no such id, another merchant's, deleted, or a mode this API key can't see. */
    private Endpoint visible(Caller caller, UUID id) {
        return store.find(caller.merchantId(), id)
                .filter(e -> Access.sees(caller, e.livemode()))
                .orElseThrow(EndpointService::notFound);
    }

    private Endpoint reread(Caller caller, UUID id) {
        return visible(caller, id);
    }

    private void save(Endpoint next, boolean clearFailingSince) {
        if (!store.update(next, clearFailingSince)) {
            throw new PaystreamException(
                    ErrorCode.CONCURRENT_MODIFICATION,
                    "The endpoint was changed by another request; read it again and retry.");
        }
    }

    static PaystreamException notFound() {
        return new PaystreamException(ErrorCode.RESOURCE_NOT_FOUND, "No such webhook endpoint.");
    }

    private static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s;
    }
}
