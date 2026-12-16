package com.paystream.ledger.infrastructure;

import static com.paystream.ledger.infrastructure.Binary.bytes;

import com.paystream.ledger.domain.AccountType;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** Reads merchants' running balances (design §2.9, §5.1). */
@Repository
public class BalanceStore {

    /** What the platform owes a merchant in one currency, in minor units. */
    public record Payable(String currency, long amount) {}

    private final JdbcTemplate jdbc;

    public BalanceStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * One row per currency the merchant has been paid in, in this mode. Uses {@code
     * idx_accounts_owner (owner_id, livemode, currency)}; a merchant has one payable account per
     * (currency, mode), so this reads a handful of rows however many payments there were.
     */
    public List<Payable> payable(UUID merchantId, boolean livemode) {
        return jdbc.query(
                """
                SELECT a.currency, b.balance
                  FROM accounts a
                  JOIN account_balances b ON b.account_id = a.id
                 WHERE a.owner_id = ? AND a.livemode = ? AND a.account_type = ?
                 ORDER BY a.currency
                """,
                (rs, n) -> new Payable(rs.getString("currency"), rs.getLong("balance")),
                bytes(merchantId),
                livemode,
                AccountType.MERCHANT_PAYABLE.name());
    }
}
