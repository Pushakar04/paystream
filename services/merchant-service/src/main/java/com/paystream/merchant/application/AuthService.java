package com.paystream.merchant.application;

import com.paystream.common.error.ErrorCode;
import com.paystream.common.error.PaystreamException;
import com.paystream.common.id.UuidV7;
import com.paystream.merchant.domain.AuditEvent;
import com.paystream.merchant.domain.Merchant;
import com.paystream.merchant.domain.MerchantUser;
import com.paystream.merchant.domain.RefreshToken;
import com.paystream.merchant.infrastructure.MerchantRepository;
import com.paystream.merchant.infrastructure.MerchantUserRepository;
import com.paystream.merchant.infrastructure.RefreshTokenRepository;
import com.paystream.merchant.security.AccessTokenIssuer;
import com.paystream.merchant.security.OpaqueTokens;
import com.paystream.merchant.security.PasswordHasher;
import com.paystream.merchant.security.SecurityProperties;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Login, refresh-token rotation and logout.
 *
 * <p>Every failure is the same {@code 401 AUTHENTICATION_FAILED}: unknown email, wrong password,
 * locked account, disabled user and replayed token are indistinguishable to the caller. The real
 * reason goes to the audit log.
 *
 * <p>Failures must still <i>commit</i> (the failed-login counter, a revoked token family). So the
 * transactional part returns an outcome and the exception is thrown only after the commit: throwing
 * inside the transaction would roll those writes back.
 */
@Service
public class AuthService {

    /** Login/refresh result. Plaintext tokens: return to the client, never log or store. */
    public record TokenPair(
            String accessToken, Duration accessTtl, String refreshToken, Duration refreshTtl) {
        @Override
        public String toString() {
            return "TokenPair[redacted]";
        }
    }

    private final MerchantUserRepository users;
    private final MerchantRepository merchants;
    private final RefreshTokenRepository refreshTokens;
    private final PasswordHasher passwordHasher;
    private final AccessTokenIssuer accessTokenIssuer;
    private final AuditLog auditLog;
    private final TransactionTemplate tx;
    private final Clock clock;
    private final Duration refreshTtl;

    public AuthService(
            MerchantUserRepository users,
            MerchantRepository merchants,
            RefreshTokenRepository refreshTokens,
            PasswordHasher passwordHasher,
            AccessTokenIssuer accessTokenIssuer,
            AuditLog auditLog,
            TransactionTemplate tx,
            Clock clock,
            SecurityProperties properties) {
        this.users = users;
        this.merchants = merchants;
        this.refreshTokens = refreshTokens;
        this.passwordHasher = passwordHasher;
        this.accessTokenIssuer = accessTokenIssuer;
        this.auditLog = auditLog;
        this.tx = tx;
        this.clock = clock;
        this.refreshTtl = properties.refreshToken().ttl();
    }

    public TokenPair login(String rawEmail, String password) {
        Optional<MerchantUser> candidate = users.findByEmail(Emails.normalize(rawEmail));
        if (candidate.isEmpty()) {
            passwordHasher.matchesDummy(password); // same cost as a real check: no timing oracle
            throw authenticationFailed();
        }
        // Slow hash outside the transaction (no DB connection held for ~50 ms).
        boolean passwordOk = passwordHasher.matches(password, candidate.get().getPasswordHash());
        UUID userId = candidate.get().getId();

        TokenPair tokens =
                tx.execute(status -> {
                    Instant now = clock.instant();
                    // Row lock: concurrent failures each increment the counter exactly
                    // once instead of overwriting each other's update.
                    MerchantUser user = users.lockById(userId).orElseThrow();
                    AuditLog.Actor actor = AuditLog.Actor.user(user.getId());
                    if (user.isLocked(now)) {
                        auditLog.record(
                                user.getMerchantId(),
                                actor,
                                AuditEvent.Action.USER_LOGIN_FAILED,
                                "user",
                                user.getId(),
                                Map.of("reason", "locked"));
                        return null;
                    }
                    if (!passwordOk) {
                        boolean locked = user.recordFailedLogin(now);
                        auditLog.record(
                                user.getMerchantId(),
                                actor,
                                AuditEvent.Action.USER_LOGIN_FAILED,
                                "user",
                                user.getId(),
                                Map.of("reason", "bad_password"));
                        if (locked) {
                            auditLog.record(
                                    user.getMerchantId(),
                                    actor,
                                    AuditEvent.Action.USER_LOCKED,
                                    "user",
                                    user.getId(),
                                    Map.of("locked_until", user.getLockedUntil().toString()));
                        }
                        return null;
                    }
                    Merchant merchant = merchants.findById(user.getMerchantId()).orElseThrow();
                    if (!user.isActive() || !merchant.isActive()) {
                        auditLog.record(
                                user.getMerchantId(),
                                actor,
                                AuditEvent.Action.USER_LOGIN_FAILED,
                                "user",
                                user.getId(),
                                Map.of("reason", "inactive"));
                        return null;
                    }
                    user.recordSuccessfulLogin(now);
                    auditLog.record(
                            user.getMerchantId(),
                            actor,
                            AuditEvent.Action.USER_LOGGED_IN,
                            "user",
                            user.getId(),
                            null);
                    return issue(user, merchant, UuidV7.next(), now);
                });
        if (tokens == null) {
            throw authenticationFailed();
        }
        return tokens;
    }

    /**
     * Rotation: the presented token becomes USED and a new one (same family) is returned.
     * Presenting a USED token again means two parties hold it, one of them an attacker; we can't
     * tell which, so the whole family is revoked and both must log in again.
     */
    public TokenPair refresh(String refreshToken) {
        if (!looksLikeRefreshToken(refreshToken)) {
            throw authenticationFailed();
        }
        String hash = OpaqueTokens.sha256Hex(refreshToken);
        TokenPair tokens =
                tx.execute(status -> {
                    Instant now = clock.instant();
                    RefreshToken token = refreshTokens.lockByTokenHash(hash).orElse(null);
                    if (token == null) {
                        return null;
                    }
                    MerchantUser user = users.findById(token.getUserId()).orElseThrow();
                    if (token.getStatus() == RefreshToken.Status.USED) {
                        refreshTokens.revokeFamily(token.getFamilyId());
                        auditLog.record(
                                user.getMerchantId(),
                                AuditLog.Actor.user(user.getId()),
                                AuditEvent.Action.REFRESH_TOKEN_REUSED,
                                "user",
                                user.getId(),
                                Map.of("family_id", token.getFamilyId().toString()));
                        return null;
                    }
                    if (token.getStatus() == RefreshToken.Status.REVOKED || token.isExpired(now)) {
                        return null;
                    }
                    Merchant merchant = merchants.findById(user.getMerchantId()).orElseThrow();
                    if (!user.isActive() || !merchant.isActive()) {
                        refreshTokens.revokeFamily(token.getFamilyId());
                        return null;
                    }
                    token.markUsed(now);
                    return issue(user, merchant, token.getFamilyId(), now);
                });
        if (tokens == null) {
            throw authenticationFailed();
        }
        return tokens;
    }

    /**
     * Revokes the token's whole family (this device's session). Always succeeds from the client's
     * point of view: logout must not reveal whether a token was valid.
     */
    public void logout(String refreshToken) {
        if (!looksLikeRefreshToken(refreshToken)) {
            return;
        }
        String hash = OpaqueTokens.sha256Hex(refreshToken);
        tx.executeWithoutResult(status ->
                refreshTokens
                        .lockByTokenHash(hash)
                        .ifPresent(t -> refreshTokens.revokeFamily(t.getFamilyId())));
    }

    private TokenPair issue(MerchantUser user, Merchant merchant, UUID familyId, Instant now) {
        String refresh = OpaqueTokens.newRefreshToken();
        refreshTokens.save(
                new RefreshToken(
                        user.getId(),
                        familyId,
                        OpaqueTokens.sha256Hex(refresh),
                        now.plus(refreshTtl),
                        now));
        return new TokenPair(
                accessTokenIssuer.issue(user, merchant),
                accessTokenIssuer.ttl(),
                refresh,
                refreshTtl);
    }

    private static boolean looksLikeRefreshToken(String token) {
        return token != null && token.startsWith("rt_") && token.length() == 46;
    }

    private static PaystreamException authenticationFailed() {
        return new PaystreamException(
                ErrorCode.AUTHENTICATION_FAILED, "Invalid email or password, or session expired.");
    }
}
