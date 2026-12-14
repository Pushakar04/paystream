package com.paystream.merchant.api;

import com.paystream.merchant.api.Dtos.AuditEventResponse;
import com.paystream.merchant.api.Dtos.AuditPageResponse;
import com.paystream.merchant.application.MerchantQueryService;
import com.paystream.merchant.security.Caller;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.ObjectMapper;

@RestController
@RequestMapping("/v1/audit-events")
public class AuditController {

    private final MerchantQueryService queries;
    private final ObjectMapper objectMapper;

    public AuditController(MerchantQueryService queries, ObjectMapper objectMapper) {
        this.queries = queries;
        this.objectMapper = objectMapper;
    }

    @GetMapping
    public AuditPageResponse list(
            @AuthenticationPrincipal Caller caller,
            @RequestParam(required = false) String cursor,
            @RequestParam(defaultValue = "20") @Min(1) @Max(100) int limit) {
        MerchantQueryService.AuditPage page = queries.auditEvents(caller, cursor, limit);
        return new AuditPageResponse(
                page.events().stream().map(e -> AuditEventResponse.of(e, objectMapper)).toList(),
                page.nextCursor() != null,
                page.nextCursor());
    }
}
