package com.paystream.recon.projection;

import com.paystream.recon.infrastructure.Binary;
import java.sql.Timestamp;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

/**
 * Upserts facts ({@code ON DUPLICATE KEY UPDATE}, never {@code INSERT IGNORE}, which would also
 * turn a CHECK violation into a silent warning). Every write is idempotent by its natural key, so a
 * redelivered event (Kafka is at-least-once) changes nothing and no inbox is needed (as built
 * §14.2):
 *
 * <ul>
 *   <li>payments, money movements, ledger postings: insert once, keep the first;
 *   <li>our operations: an UNKNOWN row takes the next answer; a final answer is never replaced (a
 *       late UNKNOWN or a redelivered older reply can't undo it).
 * </ul>
 */
@Repository
public class ProjectionStore {

    private final JdbcTemplate jdbc;

    public ProjectionStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Transactional
    public void apply(List<Fact> facts) {
        facts.forEach(this::apply);
    }

    private void apply(Fact fact) {
        switch (fact) {
            case Fact.Payment p ->
                    jdbc.update(
                            "INSERT INTO payments (payment_id, merchant_id, livemode) VALUES (?, ?,"
                                    + " ?) ON DUPLICATE KEY UPDATE payment_id = payment_id",
                            Binary.bytes(p.paymentId()),
                            Binary.bytes(p.merchantId()),
                            p.livemode());
            case Fact.Operation o ->
                    // status last: MySQL applies the assignments left to right
                    jdbc.update(
                            "INSERT INTO our_operations (request_id, payment_id, operation, status,"
                                    + " amount, business_date, updated_at, last_event_id)"
                                    + " VALUES (?, ?, ?, ?, ?, ?, ?, ?) AS n"
                                    + " ON DUPLICATE KEY UPDATE"
                                    + " amount = IF(our_operations.status = 'UNKNOWN', n.amount,"
                                    + " our_operations.amount),"
                                    + " updated_at = IF(our_operations.status = 'UNKNOWN',"
                                    + " n.updated_at, our_operations.updated_at),"
                                    + " last_event_id = IF(our_operations.status = 'UNKNOWN',"
                                    + " n.last_event_id, our_operations.last_event_id),"
                                    + " status = IF(our_operations.status = 'UNKNOWN', n.status,"
                                    + " our_operations.status)",
                            o.requestId(),
                            Binary.bytes(o.paymentId()),
                            o.operation(),
                            o.status().name(),
                            o.amount(),
                            o.businessDate(),
                            Timestamp.from(o.at()),
                            Binary.bytes(o.eventId()));
            case Fact.Movement m ->
                    jdbc.update(
                            "INSERT INTO money_movements (kind, reference, payment_id,"
                                    + " request_id, amount, occurred_at) VALUES (?, ?, ?, ?, ?, ?)"
                                    + " ON DUPLICATE KEY UPDATE kind = kind",
                            m.kind().name(),
                            Binary.bytes(m.reference()),
                            Binary.bytes(m.paymentId()),
                            m.requestId(),
                            m.amount(),
                            Timestamp.from(m.occurredAt()));
            case Fact.Posting p ->
                    jdbc.update(
                            "INSERT INTO ledger_postings (entry_type, reference, payment_id,"
                                    + " journal_entry_id, amount) VALUES (?, ?, ?, ?, ?)"
                                    + " ON DUPLICATE KEY UPDATE entry_type = entry_type",
                            p.entryType(),
                            Binary.bytes(p.reference()),
                            Binary.bytes(p.paymentId()),
                            Binary.bytes(p.journalEntryId()),
                            p.amount());
        }
    }
}
