package com.paystream.ledger.domain;

import com.paystream.common.id.IdPrefix;
import com.paystream.common.id.PublicIds;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * One movement of money: two or more lines whose debits equal their credits (design §2.3).
 *
 * <p>An entry that breaks a rule of the books <b>can't be constructed</b>: the constructor throws
 * {@link LedgerViolation}. So no code path can save one; the database's CHECKs and the invariant
 * checker (8c) are second and third lines of defence.
 *
 * <p>Rules: at least 2 lines; every amount > 0 ({@link Line}); one currency and one mode, the
 * entry's; Σ debits = Σ credits; a merchant account on a line belongs to the entry's merchant (a
 * payment of Acme's can't credit another merchant).
 *
 * @param id UUIDv7, chosen by the caller
 * @param referenceId what it is about: the payment's {@code pay_...} id
 * @param merchantId whose money it is ({@code mer_...})
 * @param idempotencyKey the business fact it records, unique in the books (design §2.11)
 * @param sourceEventId the {@code evt_...} that caused it (audit)
 * @param effectiveAt when the money moved (e.g. captured_at), not when it was booked (§4 notes)
 */
public record JournalEntry(
        UUID id,
        EntryType type,
        String referenceId,
        String merchantId,
        String idempotencyKey,
        String sourceEventId,
        String currency,
        boolean livemode,
        String description,
        Instant effectiveAt,
        List<Line> lines) {

    public JournalEntry {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(type, "type");
        PublicIds.decode(IdPrefix.PAYMENT, referenceId);
        PublicIds.decode(IdPrefix.MERCHANT, merchantId);
        PublicIds.decode(IdPrefix.EVENT, sourceEventId);
        if (idempotencyKey == null || idempotencyKey.isBlank() || idempotencyKey.length() > 100) {
            throw new LedgerViolation("idempotency key must be 1-100 characters");
        }
        currency = AccountKey.currency(currency);
        Objects.requireNonNull(description, "description");
        Objects.requireNonNull(effectiveAt, "effectiveAt");
        lines = List.copyOf(lines);
        if (lines.size() < 2) {
            throw new LedgerViolation("an entry needs at least 2 lines, had " + lines.size());
        }
        long debits = 0;
        long credits = 0;
        for (Line line : lines) {
            AccountKey account = line.account();
            if (!account.currency().equals(currency)) {
                throw new LedgerViolation(
                        "line on " + account + " is not in the entry's currency " + currency);
            }
            if (account.livemode() != livemode) {
                throw new LedgerViolation("line on " + account + " is in the other mode");
            }
            if (account.merchantId() != null && !account.merchantId().equals(merchantId)) {
                throw new LedgerViolation(
                        "line on " + account + " belongs to another merchant than " + merchantId);
            }
            // addExact: an overflow must fail loudly, never wrap around into a "balanced" entry
            if (line.direction() == Direction.DEBIT) {
                debits = Math.addExact(debits, line.amount());
            } else {
                credits = Math.addExact(credits, line.amount());
            }
        }
        if (debits != credits) {
            throw new LedgerViolation(
                    "entry "
                            + idempotencyKey
                            + " doesn't balance: debits "
                            + debits
                            + " != credits "
                            + credits);
        }
    }

    /** Σ debits, which equals Σ credits: the amount of money this entry moves. */
    public long total() {
        return lines.stream()
                .filter(l -> l.direction() == Direction.DEBIT)
                .mapToLong(Line::amount)
                .sum();
    }

    /**
     * The change to each running balance (P8-9), in the account's normal direction. Accounts
     * without a running balance are left out. Insertion-ordered by first appearance.
     */
    public Map<AccountKey, Long> runningBalanceChanges() {
        Map<AccountKey, Long> changes = new LinkedHashMap<>();
        for (Line line : lines) {
            if (line.account().type().keepsRunningBalance()) {
                changes.merge(line.account(), line.balanceEffect(), Math::addExact);
            }
        }
        return changes;
    }
}
