package com.paystream.payment.api;

import com.paystream.common.id.IdPrefix;
import com.paystream.common.id.PublicIds;
import com.paystream.payment.domain.CancellationReason;
import com.paystream.payment.domain.Money;
import com.paystream.payment.domain.Payment;
import com.paystream.payment.domain.Refund;
import com.paystream.payment.domain.RefundReason;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import java.time.Instant;
import java.util.Locale;
import java.util.Map;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

/** Request and response bodies of /v1/payments and /v1/refunds (snake_case on the wire). */
public final class PaymentDtos {

    /**
     * A payment token, never a card number: {@code tok_} plus lowercase letters, digits and
     * underscores, and no run of 13+ digits anywhere (a pasted PAN, even with a tok_ prefix).
     */
    static final String TOKEN_PATTERN = "^tok_(?!.*[0-9]{13})[a-z0-9_]{1,60}$";

    private PaymentDtos() {}

    public record CreatePaymentRequest(
            @NotNull @Positive Long amount,
            @NotNull @Pattern(regexp = "^[A-Z]{3}$", message = "must be an uppercase ISO 4217 code") String currency,
            @NotNull @Valid PaymentMethodRequest paymentMethod,
            @Pattern(regexp = "AUTOMATIC|MANUAL", message = "must be AUTOMATIC or MANUAL") String captureMethod,
            @Size(max = 64) String merchantReference,
            @Size(max = 255) String description,
            @Valid CustomerRequest customer,
            Map<String, String> metadata,
            Boolean confirm) {}

    public record PaymentMethodRequest(
            @NotNull @Pattern(regexp = "card", message = "must be card") String type,
            @NotNull @Pattern(
                            regexp = TOKEN_PATTERN,
                            message = "must be a payment token (tok_...), never card details")
                    String token) {}

    public record CustomerRequest(@Size(max = 64) String reference) {}

    public record CancelPaymentRequest(
            @Pattern(regexp = CancellationReason.API_PATTERN, message = "is not a valid reason") String cancellationReason) {}

    /** {@code amount} omitted = capture everything authorized (P7-12). */
    public record CapturePaymentRequest(@Positive Long amount) {}

    public record PaymentResponse(
            String id,
            String object,
            String status,
            long amount,
            long amountAuthorized,
            long amountCapturable,
            long amountCaptured,
            long amountRefunded,
            long amountRefundPending,
            String currency,
            String captureMethod,
            PaymentMethodResponse paymentMethod,
            String merchantReference,
            String description,
            CustomerResponse customer,
            Map<String, String> metadata,
            String cancellationReason,
            String failureCode,
            String failureMessage,
            boolean livemode,
            Instant createdAt,
            Instant expiresAt,
            Instant authorizedAt,
            Instant capturedAt) {

        private static final TypeReference<Map<String, String>> METADATA = new TypeReference<>() {};

        static PaymentResponse of(Payment p, ObjectMapper json) {
            Money amount = p.amount();
            return new PaymentResponse(
                    p.publicId(),
                    "payment",
                    p.getStatus().name(),
                    amount.minorUnits(),
                    p.amountAuthorized().minorUnits(),
                    p.amountCapturable().minorUnits(),
                    p.amountCaptured().minorUnits(),
                    p.amountRefunded().minorUnits(),
                    p.amountRefundPending().minorUnits(),
                    amount.currency().name(),
                    p.getCaptureMethod().name(),
                    new PaymentMethodResponse(
                            p.getPaymentMethodType(),
                            p.getPaymentMethodToken(),
                            p.getCardBrand(),
                            p.getCardLast4()),
                    p.getMerchantReference(),
                    p.getDescription(),
                    p.getCustomerReference() == null
                            ? null
                            : new CustomerResponse(p.getCustomerReference()),
                    p.getMetadataJson() == null
                            ? Map.of()
                            : json.readValue(p.getMetadataJson(), METADATA),
                    p.getCancellationReason() == null ? null : p.getCancellationReason().apiValue(),
                    p.getFailureCode(),
                    p.getFailureMessage(),
                    p.isLivemode(),
                    p.getCreatedAt(),
                    p.getExpiresAt(),
                    p.getAuthorizedAt(),
                    p.getCapturedAt());
        }
    }

    // --- Phase 9: refunds ---------------------------------------------------------------------

    /** {@code amount} omitted = everything still refundable. */
    public record CreateRefundRequest(
            @Positive Long amount,
            @Pattern(regexp = RefundReason.API_PATTERN, message = "is not a valid reason") String reason,
            Map<String, String> metadata) {}

    /** Status in lower case ({@code pending | succeeded | failed}, P9-5). */
    public record RefundResponse(
            String id,
            String object,
            String paymentId,
            long amount,
            String currency,
            String status,
            String reason,
            String failureCode,
            Map<String, String> metadata,
            boolean livemode,
            Instant createdAt) {

        private static final TypeReference<Map<String, String>> METADATA = new TypeReference<>() {};

        static RefundResponse of(Refund r, ObjectMapper json) {
            return new RefundResponse(
                    r.publicId(),
                    "refund",
                    PublicIds.encode(IdPrefix.PAYMENT, r.getPaymentId()),
                    r.amount().minorUnits(),
                    r.getCurrency().name(),
                    r.getStatus().name().toLowerCase(Locale.ROOT),
                    r.getReason() == null ? null : r.getReason().apiValue(),
                    r.getFailureCode(),
                    r.getMetadataJson() == null
                            ? Map.of()
                            : json.readValue(r.getMetadataJson(), METADATA),
                    r.isLivemode(),
                    r.getCreatedAt());
        }
    }

    public record PaymentMethodResponse(String type, String token, String brand, String last4) {}

    public record CustomerResponse(String reference) {}
}
