package com.paystream.reporting.archive;

import static com.paystream.reporting.infrastructure.Binary.bytes;

import java.sql.Timestamp;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * The event archive, which is also the inbox (phase-12 §2.4, §2.6, P12-2).
 *
 * <p>{@link #append} must run in the transaction that applies the event: a duplicate {@code
 * event_id} (redelivery, an outbox that published twice, a DLT replay of something already applied)
 * then means "already applied", and the event and its effects are committed together or not at all.
 * Same reasoning and the same concurrency behaviour as {@code paystream-inbox}'s {@code Inbox}:
 * InnoDB makes a concurrent duplicate wait for the first insert's commit, and MySQL rolls back only
 * the failed statement, so the caller's transaction stays usable.
 */
@Repository
public class EventArchive {

    private final JdbcTemplate jdbc;

    public EventArchive(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * @return {@code true} the first time, {@code false} if this event id is already archived
     * @throws IllegalTransactionStateException if no transaction is active
     */
    public boolean append(ArchivedEvent e) {
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalTransactionStateException(
                    "EventArchive.append must run inside the transaction that applies the event");
        }
        try {
            jdbc.update(
                    "INSERT INTO event_log (event_id, topic, kafka_partition, kafka_offset,"
                            + " event_type, event_version, aggregate_id, merchant_id, occurred_at,"
                            + " received_at, payload) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                    bytes(e.eventId()),
                    e.topic(),
                    e.partition(),
                    e.offset(),
                    e.eventType(),
                    e.eventVersion(),
                    bytes(e.aggregateId()),
                    bytes(e.merchantId()),
                    Timestamp.from(e.occurredAt()),
                    Timestamp.from(e.receivedAt()),
                    e.payload());
            return true;
        } catch (DuplicateKeyException duplicate) {
            return false;
        }
    }
}
