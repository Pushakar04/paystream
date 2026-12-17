package com.paystream.payment.infrastructure;

import com.paystream.payment.domain.Refund;
import com.paystream.payment.domain.RefundStep;
import jakarta.persistence.LockModeType;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

/**
 * Refunds whose outcome changes the payment are changed only while their payment's row is locked
 * ({@link PaymentRepository#findByIdForUpdate}): lock order payments, then refunds, like
 * saga_instances. The scheduler claims a refund alone, and changes only the refund.
 */
public interface RefundRepository extends JpaRepository<Refund, UUID> {

    /** The refund a bank reply is about ({@code <payment>:refund:<sequence>}, P9-4). */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT r FROM Refund r WHERE r.paymentId = :paymentId AND r.sequence = :sequence")
    Optional<Refund> findForUpdate(
            @Param("paymentId") UUID paymentId, @Param("sequence") int sequence);

    /**
     * Claims the most overdue refund with an inquiry to send, {@code SKIP LOCKED} (the saga
     * scheduler's pattern). Served by {@code idx_refund_due}. Must run inside a transaction.
     */
    @Query(
            value =
                    "SELECT * FROM refunds WHERE next_action = 'SEND' AND next_action_at <= :now"
                            + " ORDER BY next_action_at LIMIT 1 FOR UPDATE SKIP LOCKED",
            nativeQuery = true)
    Optional<Refund> claimDue(@Param("now") Instant now);

    /** Commands past their reply deadline (gauge {@code paystream.refunds.overdue}). */
    @Query(
            value =
                    "SELECT COUNT(*) FROM refunds WHERE next_action = 'AWAIT'"
                            + " AND next_action_at <= :now",
            nativeQuery = true)
    long countOverdue(@Param("now") Instant now);

    long countByStep(RefundStep step);
}
