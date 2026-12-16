package com.paystream.payment.api;

import com.paystream.common.id.IdPrefix;
import com.paystream.common.id.PublicIds;
import com.paystream.payment.api.PaymentDtos.CancelPaymentRequest;
import com.paystream.payment.api.PaymentDtos.CapturePaymentRequest;
import com.paystream.payment.api.PaymentDtos.CreatePaymentRequest;
import com.paystream.payment.api.PaymentDtos.PaymentResponse;
import com.paystream.payment.application.CreatePayment;
import com.paystream.payment.application.PaymentService;
import com.paystream.payment.domain.CancellationReason;
import com.paystream.payment.domain.Payment;
import com.paystream.payment.idempotency.IdempotentCall;
import com.paystream.payment.idempotency.IdempotentResult;
import com.paystream.payment.idempotency.RequestFingerprint;
import com.paystream.payment.idempotency.StoredResponse;
import com.paystream.security.Caller;
import jakarta.validation.Valid;
import java.net.URI;
import java.util.Map;
import java.util.function.Function;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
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

/**
 * HTTP mapping only: parsing, status codes and DTOs. Rules live in {@link PaymentService}.
 *
 * <p>Mutations answer with the JSON text the idempotency layer stored, so a first response and its
 * replays carry the same body; {@code Idempotency-Replayed} tells them apart.
 */
@RestController
@RequestMapping("/v1/payments")
public class PaymentController {

    private final PaymentService payments;
    private final ObjectMapper json;

    public PaymentController(PaymentService payments, ObjectMapper json) {
        this.payments = payments;
        this.json = json;
    }

    static final String REPLAYED_HEADER = "Idempotency-Replayed";
    private static final String PAYMENTS = "/v1/payments";

    @PostMapping
    public ResponseEntity<String> create(
            @AuthenticationPrincipal Caller caller,
            @RequestHeader(value = IdempotencyKeys.HEADER, required = false) String idempotencyKey,
            @Valid @RequestBody CreatePaymentRequest request) {
        IdempotentCall call = call(idempotencyKey, PAYMENTS, request);
        IdempotentResult result =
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
                                request.metadata(),
                                Boolean.TRUE.equals(request.confirm())),
                        call,
                        // 202: confirmed too, the outcome comes later (Phase 7 §5.1)
                        render(
                                Boolean.TRUE.equals(request.confirm())
                                        ? HttpStatus.ACCEPTED
                                        : HttpStatus.CREATED));
        return respond(result, true);
    }

    @GetMapping("/{paymentId}")
    public PaymentResponse get(
            @AuthenticationPrincipal Caller caller, @PathVariable String paymentId) {
        return PaymentResponse.of(
                payments.get(caller, PublicIds.decode(IdPrefix.PAYMENT, paymentId)), json);
    }

    /**
     * 202: the payment is AUTHORIZATION_PENDING; the merchant polls GET (webhooks from Phase 10).
     * The body is ignored: confirm takes no parameters yet.
     */
    @PostMapping("/{paymentId}/confirm")
    public ResponseEntity<String> confirm(
            @AuthenticationPrincipal Caller caller,
            @PathVariable String paymentId,
            @RequestHeader(value = IdempotencyKeys.HEADER, required = false)
                    String idempotencyKey) {
        IdempotentCall call = call(idempotencyKey, PAYMENTS + "/" + paymentId + "/confirm", null);
        return respond(
                payments.confirm(
                        caller,
                        PublicIds.decode(IdPrefix.PAYMENT, paymentId),
                        call,
                        render(HttpStatus.ACCEPTED)),
                false);
    }

    /** Design §5.1: MANUAL payments only; 202, the bank's answer comes later. */
    @PostMapping("/{paymentId}/capture")
    public ResponseEntity<String> capture(
            @AuthenticationPrincipal Caller caller,
            @PathVariable String paymentId,
            @RequestHeader(value = IdempotencyKeys.HEADER, required = false) String idempotencyKey,
            @Valid @RequestBody(required = false) CapturePaymentRequest request) {
        IdempotentCall call =
                call(idempotencyKey, PAYMENTS + "/" + paymentId + "/capture", request);
        return respond(
                payments.capture(
                        caller,
                        PublicIds.decode(IdPrefix.PAYMENT, paymentId),
                        request == null ? null : request.amount(),
                        call,
                        render(HttpStatus.ACCEPTED)),
                false);
    }

    @PostMapping("/{paymentId}/cancel")
    public ResponseEntity<String> cancel(
            @AuthenticationPrincipal Caller caller,
            @PathVariable String paymentId,
            @RequestHeader(value = IdempotencyKeys.HEADER, required = false) String idempotencyKey,
            @Valid @RequestBody(required = false) CancelPaymentRequest request) {
        IdempotentCall call = call(idempotencyKey, PAYMENTS + "/" + paymentId + "/cancel", request);
        CancellationReason reason =
                request == null || request.cancellationReason() == null
                        ? CancellationReason.REQUESTED_BY_CUSTOMER
                        : CancellationReason.fromApiValue(request.cancellationReason())
                                .orElseThrow(); // the @Pattern above already rejected others
        return respond(
                payments.cancel(
                        caller,
                        PublicIds.decode(IdPrefix.PAYMENT, paymentId),
                        reason,
                        call,
                        render(HttpStatus.OK)),
                false);
    }

    /** The key's format is checked first; the fingerprint covers method, path and parsed body. */
    private IdempotentCall call(String idempotencyKey, String path, Object request) {
        String key = IdempotencyKeys.require(idempotencyKey);
        return new IdempotentCall(
                key,
                "POST",
                path,
                RequestFingerprint.of(
                        "POST", path, json.valueToTree(request == null ? Map.of() : request)));
    }

    private Function<Payment, StoredResponse> render(HttpStatus status) {
        return payment ->
                new StoredResponse(
                        status.value(),
                        json.writeValueAsString(PaymentResponse.of(payment, json)),
                        "payment",
                        payment.getId());
    }

    /**
     * @param created the call created the payment: answer with its Location
     */
    private static ResponseEntity<String> respond(IdempotentResult result, boolean created) {
        StoredResponse r = result.response();
        ResponseEntity.BodyBuilder b =
                ResponseEntity.status(r.status())
                        .contentType(MediaType.APPLICATION_JSON)
                        .header(REPLAYED_HEADER, Boolean.toString(result.replayed()));
        if (created && r.status() < 300) {
            b.location(
                    URI.create(
                            PAYMENTS + "/" + PublicIds.encode(IdPrefix.PAYMENT, r.resourceId())));
        }
        return b.body(r.body());
    }
}
