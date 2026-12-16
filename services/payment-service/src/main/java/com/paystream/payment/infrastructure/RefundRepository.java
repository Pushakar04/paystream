package com.paystream.payment.infrastructure;

import com.paystream.payment.domain.Refund;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;

/**
 * Refunds are changed only while their payment's row is locked ({@link
 * PaymentRepository#findByIdForUpdate}): lock order payments, then refunds, like saga_instances.
 */
public interface RefundRepository extends JpaRepository<Refund, UUID> {}
