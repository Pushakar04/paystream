package com.paystream.merchant.application;

import com.paystream.common.error.ErrorCode;
import com.paystream.common.error.PaystreamException;
import com.paystream.merchant.domain.AuditEvent;
import com.paystream.merchant.domain.MerchantUser;
import com.paystream.merchant.domain.Permission;
import com.paystream.merchant.domain.Role;
import com.paystream.merchant.infrastructure.MerchantRepository;
import com.paystream.merchant.infrastructure.MerchantUserRepository;
import com.paystream.merchant.infrastructure.RefreshTokenRepository;
import com.paystream.merchant.security.MerchantAccess;
import com.paystream.merchant.security.PasswordHasher;
import com.paystream.merchant.security.PasswordPolicy;
import com.paystream.security.Caller;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Team management. Invariants: ADMINs can't create, change or promote OWNERs, and a merchant always
 * keeps at least one active OWNER.
 *
 * <p>Known limitation: without email infrastructure the admin sets the new member's initial
 * password. An invite-by-email flow replaces this when notifications exist (Phase 9).
 */
@Service
public class UserService {

    public record AddCommand(String email, String password, Role role) {
        @Override
        public String toString() {
            return "AddCommand[" + role + "]";
        }
    }

    private final MerchantUserRepository users;
    private final MerchantRepository merchants;
    private final RefreshTokenRepository refreshTokens;
    private final PasswordHasher passwordHasher;
    private final AuditLog auditLog;
    private final TransactionTemplate tx;
    private final Clock clock;

    public UserService(
            MerchantUserRepository users,
            MerchantRepository merchants,
            RefreshTokenRepository refreshTokens,
            PasswordHasher passwordHasher,
            AuditLog auditLog,
            TransactionTemplate tx,
            Clock clock) {
        this.users = users;
        this.merchants = merchants;
        this.refreshTokens = refreshTokens;
        this.passwordHasher = passwordHasher;
        this.auditLog = auditLog;
        this.tx = tx;
        this.clock = clock;
    }

    public List<MerchantUser> list(Caller caller) {
        caller.requireUser();
        MerchantAccess.require(caller, Permission.MANAGE_USERS);
        return users.findByMerchantIdOrderByCreatedAtAsc(caller.merchantId());
    }

    public MerchantUser add(Caller caller, AddCommand c) {
        caller.requireUser();
        MerchantAccess.require(caller, Permission.MANAGE_USERS);
        requireCanAssign(caller, c.role());
        PasswordPolicy.check(c.password());
        String email = Emails.normalize(c.email());
        String hash = passwordHasher.hash(c.password()); // outside the transaction
        try {
            return tx.execute(status -> {
                MerchantUser user =
                        users.saveAndFlush(
                                new MerchantUser(
                                        caller.merchantId(),
                                        email,
                                        hash,
                                        c.role(),
                                        clock.instant()));
                auditLog.record(
                        caller.merchantId(),
                        AuditLog.Actor.user(caller.subjectId()),
                        AuditEvent.Action.USER_ADDED,
                        "user",
                        user.getId(),
                        Map.of("role", c.role().name()));
                return user;
            });
        } catch (DataIntegrityViolationException e) {
            if (DuplicateKeys.isDuplicateEmail(e)) {
                throw new PaystreamException(
                        ErrorCode.EMAIL_ALREADY_REGISTERED,
                        "An account with this email already exists.");
            }
            throw e;
        }
    }

    /** Change role and/or status. Null means "unchanged". */
    public MerchantUser update(
            Caller caller, UUID userId, Role newRole, MerchantUser.Status newStatus) {
        caller.requireUser();
        MerchantAccess.require(caller, Permission.MANAGE_USERS);
        if (newRole != null) {
            requireCanAssign(caller, newRole);
        }
        return tx.execute(status -> {
            // Tenant-wide lock: two OWNERs demoting each other concurrently would each
            // see "2 owners, fine" and together leave zero. Serializing on the merchant
            // row makes the second one see the first one's change.
            merchants.lockById(caller.merchantId()).orElseThrow();
            MerchantUser user =
                    users.findByIdAndMerchantId(userId, caller.merchantId())
                            .orElseThrow(() ->
                                    new PaystreamException(
                                            ErrorCode.RESOURCE_NOT_FOUND, "User not found."));
            requireCanAssign(caller, user.getRole()); // ADMIN can't touch an OWNER
            Instant now = clock.instant();
            boolean losesOwnership =
                    user.getRole() == Role.OWNER
                            && user.isActive()
                            && ((newRole != null && newRole != Role.OWNER)
                                    || newStatus == MerchantUser.Status.DISABLED);
            if (losesOwnership
                    && users.countByMerchantIdAndRoleAndStatus(
                                    caller.merchantId(), Role.OWNER, MerchantUser.Status.ACTIVE)
                            <= 1) {
                throw new PaystreamException(
                        ErrorCode.LAST_OWNER,
                        "Promote another user to OWNER before changing this one.");
            }
            AuditLog.Actor actor = AuditLog.Actor.user(caller.subjectId());
            if (newRole != null && newRole != user.getRole()) {
                auditLog.record(
                        caller.merchantId(),
                        actor,
                        AuditEvent.Action.USER_ROLE_CHANGED,
                        "user",
                        user.getId(),
                        Map.of("from", user.getRole().name(), "to", newRole.name()));
                user.changeRole(newRole, now);
            }
            if (newStatus != null && newStatus != user.getStatus()) {
                auditLog.record(
                        caller.merchantId(),
                        actor,
                        AuditEvent.Action.USER_STATUS_CHANGED,
                        "user",
                        user.getId(),
                        Map.of("from", user.getStatus().name(), "to", newStatus.name()));
                user.changeStatus(newStatus, now);
                if (newStatus == MerchantUser.Status.DISABLED) {
                    // No new access tokens from now on; existing ones die within 15 min.
                    refreshTokens.revokeAllForUser(user.getId());
                }
            }
            return user;
        });
    }

    private static void requireCanAssign(Caller caller, Role target) {
        if (!MerchantAccess.role(caller).canAssign(target)) {
            throw new PaystreamException(
                    ErrorCode.INSUFFICIENT_ROLE, "Only an OWNER can manage OWNER accounts.");
        }
    }
}
