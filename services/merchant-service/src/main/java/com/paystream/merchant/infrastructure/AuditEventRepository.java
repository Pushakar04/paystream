package com.paystream.merchant.infrastructure;

import com.paystream.merchant.domain.AuditEvent;
import java.util.List;
import java.util.UUID;
import org.springframework.data.domain.Limit;
import org.springframework.data.jpa.repository.JpaRepository;

public interface AuditEventRepository extends JpaRepository<AuditEvent, UUID> {

    /** First page, newest first. Served by index (merchant_id, id). */
    List<AuditEvent> findByMerchantIdOrderByIdDesc(UUID merchantId, Limit limit);

    /** Next pages: keyset pagination ("everything older than the cursor"), never OFFSET. */
    List<AuditEvent> findByMerchantIdAndIdLessThanOrderByIdDesc(
            UUID merchantId, UUID cursor, Limit limit);

    List<AuditEvent> findByMerchantIdAndAction(UUID merchantId, AuditEvent.Action action);
}
