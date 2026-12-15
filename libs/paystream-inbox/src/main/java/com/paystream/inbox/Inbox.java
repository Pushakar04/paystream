package com.paystream.inbox;

import com.paystream.common.id.IdPrefix;
import com.paystream.common.id.InvalidPublicIdException;
import com.paystream.common.id.PublicIds;
import io.micrometer.core.instrument.MeterRegistry;
import java.nio.ByteBuffer;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * The consumer side of exactly-once <i>effects</i> (decision P7-4).
 *
 * <p>Kafka delivers at least once: after a crash, a rebalance or a retry, the same event arrives
 * again. Call {@link #firstTime} as the first statement of the transaction that applies the event:
 *
 * <pre>{@code
 * tx.executeWithoutResult(s -> {
 *     if (!inbox.firstTime("payment-service-saga", envelope.eventId())) {
 *         return;                        // already applied: skip, then commit the offset
 *     }
 *     ...apply the event...              // same transaction: both commit, or neither
 * });
 * }</pre>
 *
 * <p>Why it must be the same transaction: if the record were written in its own transaction, a
 * crash between the two commits would either lose the event (record committed, effect not) or apply
 * it twice (effect committed, record not). That is why a call outside a transaction is refused,
 * like {@code Propagation.MANDATORY}.
 *
 * <p>Concurrent duplicates (two instances during a rebalance): both INSERT the same primary key;
 * InnoDB makes the second wait for the first's commit. If the first commits, the second gets a
 * duplicate key and returns {@code false}. If the first rolls back, the second wins. No event is
 * lost or applied twice.
 *
 * <p>MySQL rolls back only the failed statement on a duplicate key, not the transaction, so the
 * caller's transaction stays usable after a {@code false}.
 */
public class Inbox {

    /** Kafka group ids: letters, digits, '.', '_', '-'. Also bounds the column (80). */
    private static final Pattern GROUP = Pattern.compile("^[A-Za-z0-9._-]{1,80}$");

    private final JdbcTemplate jdbc;
    private final MeterRegistry meters;

    public Inbox(JdbcTemplate jdbc, MeterRegistry meters) {
        this.jdbc = jdbc;
        this.meters = meters;
    }

    /**
     * Records {@code eventId} as processed by {@code consumerGroup}.
     *
     * @return {@code true} the first time, {@code false} for a duplicate
     * @throws IllegalTransactionStateException if no transaction is active
     * @throws IllegalArgumentException for a group or event id that isn't valid
     */
    public boolean firstTime(String consumerGroup, String eventId) {
        if (consumerGroup == null || !GROUP.matcher(consumerGroup).matches()) {
            throw new IllegalArgumentException("consumer group must be 1-80 of [A-Za-z0-9._-]");
        }
        UUID id;
        try {
            id = PublicIds.decode(IdPrefix.EVENT, eventId);
        } catch (InvalidPublicIdException e) {
            throw new IllegalArgumentException("event id: " + e.getMessage(), e);
        }
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalTransactionStateException(
                    "Inbox.firstTime must run inside the transaction that applies the event");
        }
        try {
            jdbc.update(
                    "INSERT INTO processed_events (consumer_group, event_id, processed_at)"
                            + " VALUES (?, ?, NOW(6))",
                    consumerGroup,
                    bytes(id));
            return true;
        } catch (DuplicateKeyException duplicate) {
            meters.counter("paystream.inbox.duplicates", "group", consumerGroup).increment();
            return false;
        }
    }

    static byte[] bytes(UUID uuid) {
        return ByteBuffer.allocate(16)
                .putLong(uuid.getMostSignificantBits())
                .putLong(uuid.getLeastSignificantBits())
                .array();
    }
}
