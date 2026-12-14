package com.paystream.payment.application;

import com.paystream.common.apikey.ApiKeyMode;
import com.paystream.common.error.ErrorCode;
import com.paystream.common.error.PaystreamException;
import com.paystream.payment.domain.Actor;
import com.paystream.payment.domain.CancellationReason;
import com.paystream.payment.domain.CaptureMethod;
import com.paystream.payment.domain.Currency;
import com.paystream.payment.domain.Money;
import com.paystream.payment.domain.Payment;
import com.paystream.payment.infrastructure.PaymentRepository;
import com.paystream.security.Caller;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.util.Map;
import java.util.UUID;
import org.springframework.orm.ObjectOptimisticLockingFailureException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

/**
 * Payment use cases. Who may do what (Phase 3 design §2.7):
 *
 * <ul>
 *   <li>create, cancel: API keys only; the key's mode decides test/live;
 *   <li>retrieve: API keys (same mode) and dashboard users of the merchant (any mode);
 *   <li>another merchant's payment is "not found", never "forbidden" (no existence leak).
 * </ul>
 */
@Service
public class PaymentService {

    static final int MAX_METADATA_KEYS = 20;
    static final int MAX_METADATA_KEY_LENGTH = 40;
    static final int MAX_METADATA_VALUE_LENGTH = 500;

    private final PaymentRepository payments;
    private final TransactionTemplate tx;
    private final PaymentProperties properties;
    private final ObjectMapper json;
    private final Clock clock;
    private final MeterRegistry meters;

    public PaymentService(
            PaymentRepository payments,
            TransactionTemplate tx,
            PaymentProperties properties,
            ObjectMapper json,
            Clock clock,
            MeterRegistry meters) {
        this.payments = payments;
        this.tx = tx;
        this.properties = properties;
        this.json = json;
        this.clock = clock;
        this.meters = meters;
    }

    public Payment create(Caller caller, CreatePayment request) {
        caller.requireApiKey();
        Currency currency =
                Currency.fromCode(request.currency())
                        .filter(properties::accepts)
                        .orElseThrow(() -> invalid("currency is not supported"));
        if (request.amount() > properties.maxAmount(currency)) {
            throw invalid(
                    "amount exceeds the maximum of "
                            + Money.of(properties.maxAmount(currency), currency).format()
                            + " per payment");
        }
        Payment.Details details =
                new Payment.Details(
                        Money.of(request.amount(), currency),
                        request.captureMethod() == null
                                ? CaptureMethod.AUTOMATIC
                                : CaptureMethod.valueOf(request.captureMethod()),
                        request.paymentMethodType(),
                        request.paymentMethodToken(),
                        request.merchantReference(),
                        request.description(),
                        request.customerReference(),
                        metadataJson(request.metadata()));
        Payment payment =
                Payment.create(
                        caller.merchantId(),
                        caller.mode() == ApiKeyMode.LIVE,
                        details,
                        actor(caller),
                        clock.instant(),
                        properties.expireAfter());
        tx.executeWithoutResult(status -> payments.save(payment));
        meters.counter("paystream.payments.transitions", "to", "CREATED").increment();
        return payment;
    }

    public Payment get(Caller caller, UUID paymentId) {
        if (!caller.isApiKey() && !caller.isUser()) {
            throw new PaystreamException(ErrorCode.FORBIDDEN, "Payments are merchant resources.");
        }
        return loadOwned(caller, paymentId);
    }

    /**
     * Optimistic locking: no row lock while deciding. If the ExpirySweeper (or another request)
     * changed the payment meanwhile, our {@code UPDATE ... WHERE version = ?} matches nothing; we
     * re-read once and re-apply the rule, which now answers truthfully ("payment is EXPIRED").
     */
    public Payment cancel(Caller caller, UUID paymentId, CancellationReason reason) {
        caller.requireApiKey();
        for (int attempt = 1; ; attempt++) {
            try {
                Payment cancelled =
                        tx.execute(status -> {
                            Payment p = loadOwned(caller, paymentId);
                            p.cancel(reason, actor(caller), clock.instant());
                            return p;
                        });
                meters.counter("paystream.payments.transitions", "to", "CANCELLED").increment();
                return cancelled;
            } catch (ObjectOptimisticLockingFailureException e) {
                meters.counter("paystream.payments.optimistic.conflicts", "operation", "cancel")
                        .increment();
                if (attempt == 2) {
                    throw new PaystreamException(
                            ErrorCode.CONCURRENT_MODIFICATION,
                            "The payment was modified concurrently; retry the request.");
                }
            }
        }
    }

    private Payment loadOwned(Caller caller, UUID paymentId) {
        Payment p =
                payments.findById(paymentId)
                        .filter(found -> found.getMerchantId().equals(caller.merchantId()))
                        .orElseThrow(() ->
                                new PaystreamException(
                                        ErrorCode.RESOURCE_NOT_FOUND, "Payment not found."));
        if (caller.isApiKey() && p.isLivemode() != (caller.mode() == ApiKeyMode.LIVE)) {
            throw new PaystreamException(
                    ErrorCode.MODE_MISMATCH,
                    "This payment is a "
                            + (p.isLivemode() ? "live" : "test")
                            + "-mode payment; use a "
                            + (p.isLivemode() ? "live" : "test")
                            + " API key.");
        }
        return p;
    }

    private String metadataJson(Map<String, String> metadata) {
        if (metadata == null || metadata.isEmpty()) {
            return null;
        }
        if (metadata.size() > MAX_METADATA_KEYS) {
            throw invalid("metadata can have at most " + MAX_METADATA_KEYS + " keys");
        }
        metadata.forEach((k, v) -> {
            if (k.isEmpty() || k.length() > MAX_METADATA_KEY_LENGTH) {
                throw invalid("metadata keys must be 1-" + MAX_METADATA_KEY_LENGTH + " chars");
            }
            if (v == null || v.length() > MAX_METADATA_VALUE_LENGTH) {
                throw invalid(
                        "metadata values must be strings of at most "
                                + MAX_METADATA_VALUE_LENGTH
                                + " chars");
            }
        });
        return json.writeValueAsString(metadata);
    }

    private static Actor actor(Caller caller) {
        return caller.isApiKey()
                ? Actor.apiKey(caller.subjectId())
                : Actor.user(caller.subjectId());
    }

    private static PaystreamException invalid(String detail) {
        return new PaystreamException(ErrorCode.VALIDATION_FAILED, detail + ".");
    }
}
