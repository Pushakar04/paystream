package com.paystream.payment.infrastructure;

import com.paystream.payment.domain.Payment;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface PaymentRepository extends JpaRepository<Payment, UUID> {

    /**
     * Claims up to {@code limit} payments that are due to expire, for the current transaction.
     *
     * <p>{@code FOR UPDATE} locks the rows until commit: a concurrent cancel waits, then finds the
     * version changed. {@code SKIP LOCKED} makes another sweeper instance skip those rows instead
     * of waiting for them, so instances work on disjoint batches with no leader election. Served by
     * {@code idx_pay_status_expires (status, expires_at)}. Must run inside a transaction.
     */
    @Query(
            value =
                    "SELECT * FROM payments WHERE status = 'CREATED' AND expires_at <= :now"
                            + " ORDER BY expires_at LIMIT :limit FOR UPDATE SKIP LOCKED",
            nativeQuery = true)
    List<Payment> claimExpired(@Param("now") Instant now, @Param("limit") int limit);
}
