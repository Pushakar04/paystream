package com.paystream.outbox;

import com.paystream.common.id.IdPrefix;
import com.paystream.common.id.PublicIds;
import com.paystream.events.EventCodec;
import com.paystream.events.EventEnvelope;
import com.paystream.events.EventType;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * The only way business code publishes an event: by writing it into the outbox inside the
 * transaction that changes the state (design §2.3).
 *
 * <pre>{@code
 * if (key.revoke(by, now)) {
 *     auditLog.record(...);
 *     outbox.append(ApiKeyEvents.revoked(key, now, request));
 * }
 * }</pre>
 *
 * <p>Like {@code Propagation.MANDATORY}: calling it with no transaction throws. Writing an event
 * "after commit" is exactly the dual write this phase removes. The check is done in code rather
 * than with {@code @Transactional}, so it holds however the bean is called (no proxy needed).
 *
 * <p>The envelope is encoded here, with the Phase 5 codec. An event that can't be encoded fails the
 * business transaction: better an error now than a committed change whose event can never be
 * published.
 */
public class OutboxWriter {

    private final OutboxRepository repository;
    private final EventCodec codec;

    public OutboxWriter(OutboxRepository repository, EventCodec codec) {
        this.repository = repository;
        this.codec = codec;
    }

    public void append(EventEnvelope envelope) {
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalTransactionStateException(
                    "OutboxWriter.append needs the business transaction: the event must commit"
                            + " together with the state change");
        }
        byte[] payload = codec.encode(envelope);
        EventType type = envelope.type();
        repository.insert(
                new NewOutboxRow(
                        PublicIds.decode(IdPrefix.EVENT, envelope.eventId()),
                        type.type(),
                        type.version(),
                        envelope.aggregateType(),
                        PublicIds.decode(type.aggregateType().idPrefix(), envelope.aggregateId()),
                        envelope.aggregateVersion(),
                        type.topic().name(),
                        type.topic().keyFor(envelope),
                        payload));
    }
}
