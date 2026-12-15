package com.paystream.merchant.application;

import com.paystream.common.error.ErrorCode;
import com.paystream.common.error.PaystreamException;
import com.paystream.merchant.application.events.MerchantEvents;
import com.paystream.merchant.domain.AuditEvent;
import com.paystream.merchant.domain.Merchant;
import com.paystream.merchant.domain.MerchantUser;
import com.paystream.merchant.domain.Role;
import com.paystream.merchant.infrastructure.MerchantRepository;
import com.paystream.merchant.infrastructure.MerchantUserRepository;
import com.paystream.merchant.security.PasswordHasher;
import com.paystream.merchant.security.PasswordPolicy;
import com.paystream.outbox.OutboxWriter;
import com.paystream.web.RequestIdFilter;
import java.time.Clock;
import java.time.Instant;
import java.util.Map;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/** Self-service sign-up: creates the merchant and its first OWNER in one transaction. */
@Service
public class RegistrationService {

    public record Command(
            String displayName,
            String legalName,
            String country,
            String defaultCurrency,
            String ownerEmail,
            String ownerPassword) {
        @Override
        public String toString() {
            return "Command[" + displayName + "]"; // never log the password
        }
    }

    public record Registered(Merchant merchant, MerchantUser owner) {}

    private final MerchantRepository merchants;
    private final MerchantUserRepository users;
    private final PasswordHasher passwordHasher;
    private final AuditLog auditLog;
    private final TransactionTemplate tx;
    private final Clock clock;

    private final OutboxWriter outbox;

    public RegistrationService(
            MerchantRepository merchants,
            MerchantUserRepository users,
            PasswordHasher passwordHasher,
            AuditLog auditLog,
            TransactionTemplate tx,
            Clock clock,
            OutboxWriter outbox) {
        this.outbox = outbox;
        this.merchants = merchants;
        this.users = users;
        this.passwordHasher = passwordHasher;
        this.auditLog = auditLog;
        this.tx = tx;
        this.clock = clock;
    }

    public Registered register(Command c) {
        PasswordPolicy.check(c.ownerPassword());
        String email = Emails.normalize(c.ownerEmail());
        // Hash BEFORE opening the transaction: Argon2 takes tens of ms and 19 MiB, and holding a
        // pooled DB connection during that would shrink effective pool capacity (Phase 1 Q2).
        String hash = passwordHasher.hash(c.ownerPassword());
        try {
            return tx.execute(status -> {
                Instant now = clock.instant();
                Merchant merchant =
                        merchants.save(
                                new Merchant(
                                        c.displayName().strip(),
                                        c.legalName() == null ? null : c.legalName().strip(),
                                        c.country(),
                                        c.defaultCurrency(),
                                        now));
                // saveAndFlush: run the INSERT now so a duplicate email fails here,
                // inside this try, rather than at commit time.
                MerchantUser owner =
                        users.saveAndFlush(
                                new MerchantUser(merchant.getId(), email, hash, Role.OWNER, now));
                auditLog.record(
                        merchant.getId(),
                        AuditLog.Actor.user(owner.getId()),
                        AuditEvent.Action.MERCHANT_REGISTERED,
                        "merchant",
                        merchant.getId(),
                        Map.of("country", merchant.getCountry()));
                outbox.append(MerchantEvents.registered(merchant, RequestIdFilter.current()));
                return new Registered(merchant, owner);
            });
        } catch (DataIntegrityViolationException e) {
            // The UNIQUE constraint is the arbiter: no "SELECT then INSERT" race window.
            if (DuplicateKeys.isDuplicateEmail(e)) {
                throw new PaystreamException(
                        ErrorCode.EMAIL_ALREADY_REGISTERED,
                        "An account with this email already exists.");
            }
            throw e;
        }
    }
}
