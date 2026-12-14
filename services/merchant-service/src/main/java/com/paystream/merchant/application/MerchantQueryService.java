package com.paystream.merchant.application;

import com.paystream.common.error.ErrorCode;
import com.paystream.common.error.PaystreamException;
import com.paystream.common.id.IdPrefix;
import com.paystream.common.id.PublicIds;
import com.paystream.merchant.domain.AuditEvent;
import com.paystream.merchant.domain.Merchant;
import com.paystream.merchant.domain.Permission;
import com.paystream.merchant.infrastructure.AuditEventRepository;
import com.paystream.merchant.infrastructure.MerchantRepository;
import com.paystream.merchant.security.MerchantAccess;
import com.paystream.security.Caller;
import java.util.List;
import org.springframework.data.domain.Limit;
import org.springframework.stereotype.Service;

/** Read-side use cases. */
@Service
public class MerchantQueryService {

    /** One page of audit events. {@code nextCursor} is null on the last page. */
    public record AuditPage(List<AuditEvent> events, String nextCursor) {}

    private final MerchantRepository merchants;
    private final AuditEventRepository auditEvents;

    public MerchantQueryService(MerchantRepository merchants, AuditEventRepository auditEvents) {
        this.merchants = merchants;
        this.auditEvents = auditEvents;
    }

    public Merchant me(Caller caller) {
        MerchantAccess.require(caller, Permission.VIEW_MERCHANT);
        return merchants
                .findById(caller.merchantId())
                .orElseThrow(() ->
                        new PaystreamException(
                                ErrorCode.RESOURCE_NOT_FOUND, "Merchant not found."));
    }

    /**
     * Keyset pagination: the cursor is the last event's id. Unlike OFFSET, the cost doesn't grow
     * with page depth, and new events arriving between pages don't shift results.
     */
    public AuditPage auditEvents(Caller caller, String cursor, int limit) {
        caller.requireUser();
        MerchantAccess.require(caller, Permission.VIEW_AUDIT_LOG);
        Limit fetch = Limit.of(limit + 1); // one extra row tells us whether another page exists
        List<AuditEvent> rows =
                cursor == null
                        ? auditEvents.findByMerchantIdOrderByIdDesc(caller.merchantId(), fetch)
                        : auditEvents.findByMerchantIdAndIdLessThanOrderByIdDesc(
                                caller.merchantId(),
                                PublicIds.decode(IdPrefix.AUDIT_EVENT, cursor),
                                fetch);
        boolean hasMore = rows.size() > limit;
        List<AuditEvent> page = hasMore ? rows.subList(0, limit) : rows;
        return new AuditPage(page, hasMore ? page.getLast().publicId() : null);
    }
}
