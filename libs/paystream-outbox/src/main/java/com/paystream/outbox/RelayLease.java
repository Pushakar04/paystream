package com.paystream.outbox;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import javax.sql.DataSource;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The relay's leader lease: one row in {@code outbox_relay_lease} (design §2.5).
 *
 * <p>Why not {@code SELECT … FOR UPDATE SKIP LOCKED} on every instance? Two relays would split the
 * ordered log between them, and one payment's events could leave in the wrong order. Why not MySQL
 * {@code GET_LOCK}? It belongs to one pooled connection and disappears silently when the pool
 * recycles it.
 */
public class RelayLease {

    private final NamedParameterJdbcTemplate jdbc;
    private final TransactionTemplate tx;

    public RelayLease(DataSource dataSource) {
        this.jdbc = new NamedParameterJdbcTemplate(dataSource);
        this.tx = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
    }

    /**
     * Takes the lease if it is free or expired, or renews it if {@code owner} already holds it.
     *
     * <p>MySQL evaluates single-table {@code SET} assignments <b>left to right</b>, each seeing the
     * values assigned before it. {@code token} is therefore computed first, from the <i>old</i>
     * owner and expiry: it stays the same on a renewal and goes up by one on every takeover
     * (including our own re-take after our lease ran out, since another instance may have acted in
     * between).
     *
     * @return the fencing token if {@code owner} holds the lease now
     */
    public OptionalLong tryAcquire(String owner, Duration ttl) {
        return tx.execute(status -> {
            int updated =
                    jdbc.update(
                            """
                            UPDATE outbox_relay_lease
                               SET token = IF(owner = :owner AND expires_at > NOW(6), token, token + 1),
                                   owner = :owner,
                                   expires_at = NOW(6) + INTERVAL :ttlMicros MICROSECOND
                             WHERE name = :name
                               AND (owner = :owner OR expires_at <= NOW(6))
                            """,
                            new MapSqlParameterSource()
                                    .addValue("owner", owner)
                                    .addValue("ttlMicros", ttl.toNanos() / 1_000)
                                    .addValue("name", OutboxRepository.LEASE_NAME));
            if (updated == 0) {
                return OptionalLong.empty();
            }
            // Same transaction: our exclusive row lock from the UPDATE is still held.
            List<Long> token =
                    jdbc.queryForList(
                            "SELECT token FROM outbox_relay_lease WHERE name = :name",
                            Map.of("name", OutboxRepository.LEASE_NAME),
                            Long.class);
            return OptionalLong.of(token.get(0));
        });
    }

    /** Gives the lease up at once (graceful shutdown), so another instance needn't wait for TTL. */
    public void release(String owner) {
        jdbc.update(
                """
                UPDATE outbox_relay_lease
                   SET owner = NULL, expires_at = '1970-01-01 00:00:01'
                 WHERE name = :name AND owner = :owner
                """,
                Map.of("name", OutboxRepository.LEASE_NAME, "owner", owner));
    }
}
