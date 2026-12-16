package com.paystream.ledger.infrastructure;

import static com.paystream.ledger.infrastructure.Binary.bytes;

import com.paystream.common.id.UuidV7;
import com.paystream.ledger.domain.AccountKey;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * Accounts are opened on first use (P8-2): the first capture in a currency and mode opens the
 * platform accounts, a merchant's first capture opens its payable account.
 *
 * <p>Two postings may open the same account at the same moment (F8-i). The unique {@code code}
 * decides: the second {@code INSERT} waits on the first one's key lock, then does nothing, and both
 * read the one row that exists. A merchant account gets its balance row (0) in the same transaction
 * that opens it, so no account is ever seen without one.
 */
@Repository
public class AccountStore {

    private final JdbcTemplate jdbc;

    public AccountStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * The account's id, opening it if it doesn't exist yet. Call inside the posting transaction.
     *
     * <p>Opening uses only INSERT, the one write {@code ledger_app} has on {@code accounts}. (8a
     * used {@code INSERT ... ON DUPLICATE KEY UPDATE id = id}: MySQL requires the UPDATE privilege
     * for that clause even when nothing is updated, so in a real deployment every first capture
     * failed. Found by the Phase 8 E2E; §14.2.)
     *
     * <p>Two transactions opening the same account: the second INSERT waits on the unique key until
     * the first commits, then fails with a duplicate key. InnoDB rolls back only that statement, so
     * this transaction carries on, and reads the winner with a <b>locking</b> read: a plain SELECT
     * would read this transaction's REPEATABLE READ snapshot, which may predate the winner.
     */
    public UUID idFor(AccountKey key, Instant now) {
        UUID existing = find(key, "");
        if (existing != null) {
            return existing;
        }
        UUID id = UuidV7.next();
        try {
            jdbc.update(
                    """
                    INSERT INTO accounts (id, code, account_type, owner_type, owner_id, currency,
                                          livemode, normal_balance, created_at)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """,
                    bytes(id),
                    key.code(),
                    key.type().name(),
                    key.type().ownerType().name(),
                    bytes(key.ownerId()),
                    key.currency(),
                    key.livemode(),
                    key.type().normalBalance().name(),
                    Timestamp.from(now));
        } catch (DuplicateKeyException opened) { // another transaction opened it first
            UUID winner = find(key, " FOR SHARE");
            if (winner == null) {
                throw new IllegalStateException("account " + key + " neither found nor created");
            }
            return winner; // its balance row came with it, in the same transaction
        }
        if (key.type().keepsRunningBalance()) {
            jdbc.update(
                    "INSERT INTO account_balances (account_id, balance, version, updated_at)"
                            + " VALUES (?, 0, 0, ?)",
                    bytes(id),
                    Timestamp.from(now));
        }
        return id;
    }

    /** {@code lock}: "" for a consistent read, " FOR SHARE" for the latest committed row. */
    private UUID find(AccountKey key, String lock) {
        List<UUID> ids =
                jdbc.query(
                        "SELECT id FROM accounts WHERE code = ?" + lock,
                        (rs, n) -> Binary.uuid(rs.getBytes(1)),
                        key.code());
        return ids.isEmpty() ? null : ids.getFirst();
    }
}
