package com.paystream.payment.infrastructure;

import com.paystream.payment.domain.Payment;
import jakarta.persistence.LockModeType;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface PaymentRepository extends JpaRepository<Payment, UUID> {

    /**
     * The payment, row-locked until commit: every merchant operation that changes a payment loads
     * it this way. Without the lock, two such requests both insert their history row first (the
     * foreign key takes a shared lock on the payment) and then both try to UPDATE it: a deadlock
     * (found by the 7d cancel-vs-capture race test). With it, the second request waits and then
     * reads the truth ("payment is CANCELLED"). Lock order: payments, then saga_instances.
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT p FROM Payment p WHERE p.id = :id")
    Optional<Payment> findByIdForUpdate(@Param("id") UUID id);

    /**
     * Claims up to {@code limit} payments that are due to expire, for the current transaction.
     *
     * <p>{@code FOR UPDATE} locks the rows until commit: a concurrent cancel waits, then finds the
     * version changed. {@code SKIP LOCKED} makes another sweeper instance skip those rows instead
     * of waiting for them, so instances work on disjoint batches with no leader election. Served by
     * {@code idx_pay_status_expires (status, expires_at)}: one status per query, so the index gives
     * the order and no filesort is needed (an {@code IN} list would sort every due row). Must run
     * inside a transaction.
     */
    @Query(
            value =
                    "SELECT * FROM payments WHERE status = :status AND expires_at <= :now"
                            + " ORDER BY expires_at LIMIT :limit FOR UPDATE SKIP LOCKED",
            nativeQuery = true)
    List<Payment> claimExpired(
            @Param("status") String status, @Param("now") Instant now, @Param("limit") int limit);
}
