package com.paystream.payment.saga;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface SagaRepository extends JpaRepository<SagaInstance, UUID> {

    /**
     * Claims the most overdue saga with something to send (design §2.10). {@code SKIP LOCKED}: each
     * saga is independent, so instances take different ones instead of queueing. The row lock plus
     * the saga's {@code @Version} serialise the scheduler against the reply consumer. Served by
     * {@code idx_saga_due (status, next_action, next_action_at)}. Must run inside a transaction.
     */
    @Query(
            value =
                    "SELECT * FROM saga_instances WHERE status = 'RUNNING' AND next_action = 'SEND'"
                            + " AND next_action_at <= :now ORDER BY next_action_at LIMIT 1"
                            + " FOR UPDATE SKIP LOCKED",
            nativeQuery = true)
    Optional<SagaInstance> claimDue(@Param("now") Instant now);

    /** Commands past their reply deadline (gauge {@code paystream.saga.overdue}). */
    @Query(
            value =
                    "SELECT COUNT(*) FROM saga_instances WHERE status = 'RUNNING'"
                            + " AND next_action = 'AWAIT' AND next_action_at <= :now",
            nativeQuery = true)
    long countOverdue(@Param("now") Instant now);

    long countByStatus(SagaStatus status);
}
