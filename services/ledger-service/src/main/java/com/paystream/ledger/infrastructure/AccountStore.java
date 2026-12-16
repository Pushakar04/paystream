package com.paystream.ledger.infrastructure;

import static com.paystream.ledger.infrastructure.Binary.bytes;

import com.paystream.common.id.UuidV7;
import com.paystream.ledger.domain.AccountKey;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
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
     */
    public UUID idFor(AccountKey key, Instant now) {
        UUID existing = find(key);
        if (existing != null) {
            return existing;
        }
        UUID id = UuidV7.next();
        jdbc.update(
                """
                INSERT INTO accounts (id, code, account_type, owner_type, owner_id, currency,
                                      livemode, normal_balance, created_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                ON DUPLICATE KEY UPDATE id = id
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
        UUID actual = find(key);
        if (actual == null) {
            throw new IllegalStateException("account " + key + " neither found nor created");
        }
        if (actual.equals(id) && key.type().keepsRunningBalance()) {
            jdbc.update(
                    "INSERT INTO account_balances (account_id, balance, version, updated_at)"
                            + " VALUES (?, 0, 0, ?)",
                    bytes(id),
                    Timestamp.from(now));
        }
        return actual;
    }

    private UUID find(AccountKey key) {
        List<UUID> ids =
                jdbc.query(
                        "SELECT id FROM accounts WHERE code = ?",
                        (rs, n) -> Binary.uuid(rs.getBytes(1)),
                        key.code());
        return ids.isEmpty() ? null : ids.getFirst();
    }
}
