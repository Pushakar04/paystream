package com.paystream.payment.api;

import com.paystream.common.id.IdPrefix;
import com.paystream.common.id.PublicIds;
import com.paystream.payment.api.PaymentDtos.CreateRefundRequest;
import com.paystream.payment.api.PaymentDtos.RefundResponse;
import com.paystream.payment.application.CreateRefund;
import com.paystream.payment.application.RefundService;
import com.paystream.payment.domain.RefundReason;
import com.paystream.payment.idempotency.IdempotentCall;
import com.paystream.payment.idempotency.StoredResponse;
import com.paystream.security.Caller;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.ObjectMapper;

/**
 * HTTP mapping of refunds (Phase 9 design §5.1). Rules live in {@link RefundService}.
 *
 * <p>Created under the payment it refunds, retrieved on its own: {@code POST
 * /v1/payments/{id}/refunds}, {@code GET /v1/refunds/{id}}. 202: the refund is {@code pending}; the
 * bank's answer comes later.
 */
@RestController
public class RefundController {

    private static final String REFUNDS = "/v1/refunds";

    private final RefundService refunds;
    private final ObjectMapper json;

    public RefundController(RefundService refunds, ObjectMapper json) {
        this.refunds = refunds;
        this.json = json;
    }

    @PostMapping("/v1/payments/{paymentId}/refunds")
    public ResponseEntity<String> create(
            @AuthenticationPrincipal Caller caller,
            @PathVariable String paymentId,
            @RequestHeader(value = IdempotencyKeys.HEADER, required = false) String idempotencyKey,
            @Valid @RequestBody(required = false) CreateRefundRequest request) {
        IdempotentCall call =
                IdempotentHttp.call(
                        json, idempotencyKey, "/v1/payments/" + paymentId + "/refunds", request);
        CreateRefundRequest body =
                request == null ? new CreateRefundRequest(null, null, null) : request;
        return IdempotentHttp.respond(
                refunds.create(
                        caller,
                        PublicIds.decode(IdPrefix.PAYMENT, paymentId),
                        new CreateRefund(
                                body.amount(),
                                body.reason() == null
                                        ? null
                                        : RefundReason.fromApiValue(body.reason())
                                                .orElseThrow(), // @Pattern rejected others
                                body.metadata()),
                        call,
                        refund ->
                                new StoredResponse(
                                        HttpStatus.ACCEPTED.value(),
                                        json.writeValueAsString(RefundResponse.of(refund, json)),
                                        "refund",
                                        refund.getId())),
                IdPrefix.REFUND,
                REFUNDS);
    }

    @GetMapping(REFUNDS + "/{refundId}")
    public RefundResponse get(
            @AuthenticationPrincipal Caller caller, @PathVariable String refundId) {
        return RefundResponse.of(
                refunds.get(caller, PublicIds.decode(IdPrefix.REFUND, refundId)), json);
    }
}
