package com.paystream.merchant.application;

import com.paystream.common.apikey.ApiKeyFormat;
import com.paystream.common.apikey.ApiKeyMode;
import com.paystream.common.error.ErrorCode;
import com.paystream.common.error.PaystreamException;
import com.paystream.merchant.application.events.MerchantEvents;
import com.paystream.merchant.domain.ApiKey;
import com.paystream.merchant.domain.AuditEvent;
import com.paystream.merchant.domain.Merchant;
import com.paystream.merchant.domain.Permission;
import com.paystream.merchant.infrastructure.ApiKeyRepository;
import com.paystream.merchant.infrastructure.MerchantRepository;
import com.paystream.merchant.security.ApiKeyHasher;
import com.paystream.merchant.security.MerchantAccess;
import com.paystream.merchant.security.SecurityProperties;
import com.paystream.outbox.OutboxWriter;
import com.paystream.security.Caller;
import com.paystream.web.RequestIdFilter;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/** API key lifecycle: create, list, rotate, revoke, and verification for the gateway. */
@Service
public class ApiKeyService {

    /** A new key with its plaintext. The plaintext is returned once and never stored. */
    public record IssuedKey(ApiKey key, String plaintext) {
        @Override
        public String toString() {
            return "IssuedKey[" + key.getKeyPrefix() + "]";
        }
    }

    /** Result of a successful verification, for the gateway's passport and cache. */
    public record VerifiedKey(ApiKey key, Merchant merchant) {}

    private final ApiKeyRepository keys;
    private final MerchantRepository merchants;
    private final ApiKeyHasher hasher;
    private final AuditLog auditLog;
    private final OutboxWriter outbox;
    private final TransactionTemplate tx;
    private final Clock clock;
    private final int maxActivePerMode;
    private final Duration lastUsedResolution;

    public ApiKeyService(
            ApiKeyRepository keys,
            MerchantRepository merchants,
            ApiKeyHasher hasher,
            AuditLog auditLog,
            TransactionTemplate tx,
            Clock clock,
            SecurityProperties properties,
            OutboxWriter outbox) {
        this.outbox = outbox;
        this.keys = keys;
        this.merchants = merchants;
        this.hasher = hasher;
        this.auditLog = auditLog;
        this.tx = tx;
        this.clock = clock;
        this.maxActivePerMode = properties.apiKey().maxActivePerMode();
        this.lastUsedResolution = properties.apiKey().lastUsedResolution();
    }

    public IssuedKey create(Caller caller, String name, ApiKeyMode mode) {
        caller.requireUser(); // a leaked API key must not be able to mint more keys
        MerchantAccess.require(caller, Permission.manageKeys(mode));
        return tx.execute(status -> {
            // Lock the merchant row: serializes concurrent creates for this tenant, so
            // two requests at 9 keys can't both pass the limit check.
            Merchant merchant = merchants.lockById(caller.merchantId()).orElseThrow();
            if (mode == ApiKeyMode.LIVE && !merchant.isLiveModeEnabled()) {
                throw new PaystreamException(
                        ErrorCode.LIVE_MODE_NOT_ENABLED,
                        "Live keys can be created once live mode is enabled.");
            }
            Instant now = clock.instant();
            if (keys.countUsable(merchant.getId(), mode, now) >= maxActivePerMode) {
                throw new PaystreamException(
                        ErrorCode.API_KEY_LIMIT_REACHED,
                        "At most "
                                + maxActivePerMode
                                + " active "
                                + mode.lower()
                                + " keys are allowed. Revoke one first.");
            }
            IssuedKey issued = newKey(merchant.getId(), mode, name, caller, now);
            auditLog.record(
                    merchant.getId(),
                    AuditLog.Actor.user(caller.subjectId()),
                    AuditEvent.Action.API_KEY_CREATED,
                    "api_key",
                    issued.key().getId(),
                    Map.of("mode", mode.lower(), "prefix", issued.key().getKeyPrefix()));
            return issued;
        });
    }

    public List<ApiKey> list(Caller caller) {
        caller.requireUser();
        MerchantAccess.require(caller, Permission.VIEW_API_KEYS);
        return keys.findByMerchantIdOrderByCreatedAtDesc(caller.merchantId());
    }

    /**
     * Zero-downtime rotation: a new key is issued and the old one keeps working for the grace
     * period, so the merchant can deploy the new key before the old one stops. A grace of 0 revokes
     * the old key immediately (e.g. it leaked).
     *
     * <p>With a grace period nothing is sent to the gateways: an entry they cached before the
     * rotation lives at most 5 minutes (L2 TTL), far less than the shortest grace (1 h), and the
     * next fill carries the new {@code expires_at}.
     */
    public IssuedKey rotate(Caller caller, UUID keyId, int gracePeriodHours) {
        caller.requireUser();
        requireAnyKeyPermission(caller);
        return tx.execute(status -> {
            ApiKey current = lockOwnedKey(caller, keyId);
            MerchantAccess.require(caller, Permission.manageKeys(current.getMode()));
            Instant now = clock.instant();
            IssuedKey fresh =
                    newKey(
                            current.getMerchantId(),
                            current.getMode(),
                            current.getName(),
                            caller,
                            now);
            if (gracePeriodHours == 0) {
                current.expireAt(now, fresh.key().getId());
                current.revoke(caller.subjectId(), now);
                outbox.append(MerchantEvents.apiKeyRevoked(current, RequestIdFilter.current()));
            } else {
                current.expireAt(now.plus(Duration.ofHours(gracePeriodHours)), fresh.key().getId());
            }
            auditLog.record(
                    current.getMerchantId(),
                    AuditLog.Actor.user(caller.subjectId()),
                    AuditEvent.Action.API_KEY_ROTATED,
                    "api_key",
                    current.getId(),
                    Map.of(
                            "new_key_id",
                            fresh.key().publicId(),
                            "grace_period_hours",
                            gracePeriodHours));
            return fresh;
        });
    }

    /**
     * Idempotent: revoking a revoked key returns normally and emits nothing. The gateways learn
     * about a revocation from the {@code api_key.revoked} event (Phase 6): MySQL is the only thing
     * this call depends on.
     */
    public void revoke(Caller caller, UUID keyId) {
        caller.requireUser();
        requireAnyKeyPermission(caller);
        tx.executeWithoutResult(status -> {
            ApiKey key = lockOwnedKey(caller, keyId);
            MerchantAccess.require(caller, Permission.manageKeys(key.getMode()));
            if (key.revoke(caller.subjectId(), clock.instant())) {
                // only a real state change is announced: revoking twice emits one event
                outbox.append(MerchantEvents.apiKeyRevoked(key, RequestIdFilter.current()));
                auditLog.record(
                        key.getMerchantId(),
                        AuditLog.Actor.user(caller.subjectId()),
                        AuditEvent.Action.API_KEY_REVOKED,
                        "api_key",
                        key.getId(),
                        Map.of("prefix", key.getKeyPrefix()));
            }
        });
    }

    /**
     * Gateway-only verification. Every negative outcome is {@code Optional.empty()}: the gateway
     * answers 401 without learning (or leaking) which check failed.
     */
    public Optional<VerifiedKey> verify(String presentedKey) {
        Optional<ApiKeyFormat.ParsedKey> parsed = ApiKeyFormat.parse(presentedKey);
        if (parsed.isEmpty()) {
            return Optional.empty();
        }
        ApiKeyFormat.ParsedKey p = parsed.get();
        Instant now = clock.instant();
        Optional<ApiKey> found =
                keys.findByKeyPrefix(p.prefix())
                        .filter(k -> k.getMode() == p.mode())
                        .filter(k ->
                                hasher.matches(p.secret(), k.getSecretHash(), k.getPepperVersion()))
                        .filter(k -> k.isUsable(now));
        if (found.isEmpty()) {
            return Optional.empty();
        }
        ApiKey key = found.get();
        Optional<Merchant> merchant =
                merchants.findById(key.getMerchantId()).filter(Merchant::isActive);
        if (merchant.isEmpty()) {
            return Optional.empty();
        }
        // Called only on gateway cache misses, and throttled again here: a few writes per key per
        // hour, not one per API call.
        tx.executeWithoutResult(
                s -> keys.touchLastUsed(key.getId(), now, now.minus(lastUsedResolution)));
        return Optional.of(new VerifiedKey(key, merchant.get()));
    }

    private IssuedKey newKey(
            UUID merchantId, ApiKeyMode mode, String name, Caller caller, Instant now) {
        ApiKeyFormat.GeneratedKey generated = ApiKeyFormat.generate(mode);
        int pepper = hasher.currentVersion();
        ApiKey key =
                keys.save(
                        new ApiKey(
                                merchantId,
                                mode,
                                generated.parts().prefix(),
                                hasher.hash(generated.parts().secret(), pepper),
                                pepper,
                                name.strip(),
                                caller.subjectId(),
                                now));
        // create and rotate both come here: every new key is announced, in the caller's transaction
        outbox.append(MerchantEvents.apiKeyCreated(key, RequestIdFilter.current()));
        return new IssuedKey(key, generated.plaintext());
    }

    /** Another tenant's key is "not found" (404), never "forbidden": no existence oracle. */
    private ApiKey lockOwnedKey(Caller caller, UUID keyId) {
        return keys.lockByIdAndMerchantId(keyId, caller.merchantId())
                .orElseThrow(() ->
                        new PaystreamException(ErrorCode.RESOURCE_NOT_FOUND, "API key not found."));
    }

    private static void requireAnyKeyPermission(Caller caller) {
        if (!MerchantAccess.can(caller, Permission.MANAGE_TEST_KEYS)
                && !MerchantAccess.can(caller, Permission.MANAGE_LIVE_KEYS)) {
            MerchantAccess.require(caller, Permission.MANAGE_TEST_KEYS); // throws INSUFFICIENT_ROLE
        }
    }
}
