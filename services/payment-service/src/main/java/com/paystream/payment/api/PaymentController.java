package com.paystream.payment.api;

import com.paystream.common.id.IdPrefix;
import com.paystream.common.id.PublicIds;
import com.paystream.payment.api.PaymentDtos.CancelPaymentRequest;
import com.paystream.payment.api.PaymentDtos.CreatePaymentRequest;
import com.paystream.payment.api.PaymentDtos.PaymentResponse;
import com.paystream.payment.application.CreatePayment;
import com.paystream.payment.application.PaymentService;
import com.paystream.payment.domain.CancellationReason;
import com.paystream.payment.domain.Payment;
import com.paystream.security.Caller;
import jakarta.validation.Valid;
import java.net.URI;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.ObjectMapper;

/** HTTP mapping only: parsing, status codes and DTOs. Rules live in {@link PaymentService}. */
@RestController
@RequestMapping("/v1/payments")
public class PaymentController {

    private final PaymentService payments;
    private final ObjectMapper json;

    public PaymentController(PaymentService payments, ObjectMapper json) {
        this.payments = payments;
        this.json = json;
    }

    @PostMapping
    public ResponseEntity<PaymentResponse> create(
            @AuthenticationPrincipal Caller caller,
            @RequestHeader(value = IdempotencyKeys.HEADER, required = false) String idempotencyKey,
            @Valid @RequestBody CreatePaymentRequest request) {
        IdempotencyKeys.require(idempotencyKey);
        Payment payment =
                payments.create(
                        caller,
                        new CreatePayment(
                                request.amount(),
                                request.currency(),
                                request.captureMethod(),
                                request.paymentMethod().type(),
                                request.paymentMethod().token(),
                                request.merchantReference(),
                                request.description(),
                                request.customer() == null ? null : request.customer().reference(),
                                request.metadata()));
        return ResponseEntity.created(URI.create("/v1/payments/" + payment.publicId()))
                .body(PaymentResponse.of(payment, json));
    }

    @GetMapping("/{paymentId}")
    public PaymentResponse get(
            @AuthenticationPrincipal Caller caller, @PathVariable String paymentId) {
        return PaymentResponse.of(
                payments.get(caller, PublicIds.decode(IdPrefix.PAYMENT, paymentId)), json);
    }

    @PostMapping("/{paymentId}/cancel")
    public PaymentResponse cancel(
            @AuthenticationPrincipal Caller caller,
            @PathVariable String paymentId,
            @RequestHeader(value = IdempotencyKeys.HEADER, required = false) String idempotencyKey,
            @Valid @RequestBody(required = false) CancelPaymentRequest request) {
        IdempotencyKeys.require(idempotencyKey);
        CancellationReason reason =
                request == null || request.cancellationReason() == null
                        ? CancellationReason.REQUESTED_BY_CUSTOMER
                        : CancellationReason.fromApiValue(request.cancellationReason())
                                .orElseThrow(); // the @Pattern above already rejected others
        return PaymentResponse.of(
                payments.cancel(caller, PublicIds.decode(IdPrefix.PAYMENT, paymentId), reason),
                json);
    }
}
