package com.paystream.ledger.infrastructure;

import static com.paystream.ledger.infrastructure.Binary.bytes;

import com.paystream.common.id.IdPrefix;
import com.paystream.common.id.PublicIds;
import com.paystream.ledger.domain.AccountKey;
import com.paystream.ledger.domain.JournalEntry;
import com.paystream.ledger.domain.Line;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * Writes journal entries, their lines and the running balances they move. Only INSERTs on the
 * journal tables: the database user couldn't do anything else (design §2.7).
 */
@Repository
public class JournalStore {

    private final JdbcTemplate jdbc;

    public JournalStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Inserts the entry's header. Returns false, having written nothing, if an entry with the same
     * idempotency key exists (design §2.11).
     *
     * <p>In MySQL a duplicate-key error rolls back only the failed <b>statement</b>, not the
     * transaction, so the caller's transaction (and, from 8b, its inbox row) stays usable. That is
     * InnoDB behaviour: in PostgreSQL the whole transaction would be aborted.
     */
    public boolean insertHeader(JournalEntry e, Instant now) {
        try {
            jdbc.update(
                    """
                    INSERT INTO journal_entries (id, entry_type, reference_type, reference_id,
                        merchant_id, idempotency_key, source_event_id, reverses_entry_id, currency,
                        livemode, description, effective_at, created_at)
                    VALUES (?, ?, 'PAYMENT', ?, ?, ?, ?, NULL, ?, ?, ?, ?, ?)
                    """,
                    bytes(e.id()),
                    e.type().name(),
                    bytes(PublicIds.decode(IdPrefix.PAYMENT, e.referenceId())),
                    bytes(PublicIds.decode(IdPrefix.MERCHANT, e.merchantId())),
                    e.idempotencyKey(),
                    bytes(PublicIds.decode(IdPrefix.EVENT, e.sourceEventId())),
                    e.currency(),
                    e.livemode(),
                    e.description(),
                    Timestamp.from(e.effectiveAt()),
                    Timestamp.from(now));
            return true;
        } catch (DuplicateKeyException duplicate) {
            if (existing(e.idempotencyKey()).isEmpty()) {
                throw duplicate; // some other unique key: not an idempotent replay
            }
            return false;
        }
    }

    public void insertLines(JournalEntry e, Map<AccountKey, UUID> accountIds, Instant now) {
        List<Object[]> rows =
                e.lines().stream()
                        .map((Line l) ->
                                new Object[] {
                                    bytes(e.id()),
                                    bytes(accountIds.get(l.account())),
                                    l.direction().name(),
                                    l.amount(),
                                    e.currency(),
                                    Timestamp.from(now)
                                })
                        .toList();
        jdbc.batchUpdate(
                "INSERT INTO ledger_lines (journal_entry_id, account_id, direction, amount,"
                        + " currency, created_at) VALUES (?, ?, ?, ?, ?, ?)",
                rows);
    }

    /**
     * One atomic statement, not read-modify-write: the row lock is taken here and held until the
     * posting commits, so concurrent postings for one merchant run one after another (F8-h).
     */
    public void moveBalance(UUID accountId, long change, Instant now) {
        int updated =
                jdbc.update(
                        "UPDATE account_balances SET balance = balance + ?, version = version + 1,"
                                + " updated_at = ? WHERE account_id = ?",
                        change,
                        Timestamp.from(now),
                        bytes(accountId));
        if (updated != 1) {
            throw new IllegalStateException("account " + accountId + " has no balance row");
        }
    }

    /**
     * The entry already booked for this business fact: its currency, mode and amount moved.
     *
     * <p>Locking reads ({@code FOR SHARE}): called right after {@link #insertHeader} lost to
     * another transaction, so the entry was committed <b>after</b> this transaction may have taken
     * its REPEATABLE READ snapshot. A plain SELECT would then miss it (§14.2).
     */
    public Optional<Booked> existing(String idempotencyKey) {
        return jdbc
                .query(
                        """
                        SELECT e.id, e.currency, e.livemode, e.merchant_id
                          FROM journal_entries e WHERE e.idempotency_key = ? FOR SHARE
                        """,
                        (rs, n) ->
                                new Booked(
                                        rs.getString(2),
                                        rs.getBoolean(3),
                                        PublicIds.encode(
                                                IdPrefix.MERCHANT, Binary.uuid(rs.getBytes(4))),
                                        debits(rs.getBytes(1))),
                        idempotencyKey)
                .stream()
                .findFirst();
    }

    private long debits(byte[] entryId) {
        return jdbc.queryForObject(
                "SELECT COALESCE(SUM(amount), 0) FROM ledger_lines"
                        + " WHERE journal_entry_id = ? AND direction = 'DEBIT' FOR SHARE",
                Long.class,
                entryId);
    }

    /** What an existing entry booked, to tell a replay from a conflicting fact. */
    public record Booked(String currency, boolean livemode, String merchantId, long total) {}
}
