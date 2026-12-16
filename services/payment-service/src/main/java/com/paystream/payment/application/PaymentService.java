package com.paystream.payment.application;

import com.paystream.common.apikey.ApiKeyMode;
import com.paystream.common.error.ErrorCode;
import com.paystream.common.error.PaystreamException;
import com.paystream.outbox.OutboxWriter;
import com.paystream.payment.application.events.PaymentEvents;
import com.paystream.payment.domain.Actor;
import com.paystream.payment.domain.CancellationReason;
import com.paystream.payment.domain.CaptureMethod;
import com.paystream.payment.domain.Currency;
import com.paystream.payment.domain.Money;
import com.paystream.payment.domain.Payment;
import com.paystream.payment.idempotency.IdempotencyScope;
import com.paystream.payment.idempotency.IdempotentCall;
import com.paystream.payment.idempotency.IdempotentExecutor;
import com.paystream.payment.idempotency.IdempotentResult;
import com.paystream.payment.idempotency.StoredResponse;
import com.paystream.payment.infrastructure.PaymentRepository;
import com.paystream.payment.saga.SagaService;
import com.paystream.security.Caller;
import com.paystream.web.RequestIdFilter;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.Supplier;
import org.springframework.dao.ConcurrencyFailureException;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;

/**
 * Payment use cases. Who may do what (Phase 3 design §2.7):
 *
 * <ul>
 *   <li>create, confirm, cancel: API keys only; the key's mode decides test/live;
 *   <li>retrieve: API keys (same mode) and dashboard users of the merchant (any mode);
 *   <li>another merchant's payment is "not found", never "forbidden" (no existence leak).
 * </ul>
 *
 * <p>Mutations run through {@link IdempotentExecutor} (Phase 4): authorization first, so a key can
 * never replay a response to a caller who may not make the request; then the executor, which runs
 * the work and records its response in one transaction. The HTTP layer supplies {@code render},
 * because what a response looks like is its business, not this class's.
 */
@Service
public class PaymentService {

    static final int MAX_METADATA_KEYS = 20;
    static final int MAX_METADATA_KEY_LENGTH = 40;
    static final int MAX_METADATA_VALUE_LENGTH = 500;

    private final PaymentRepository payments;
    private final IdempotentExecutor idempotency;
    private final PaymentProperties properties;
    private final ObjectMapper json;
    private final Clock clock;
    private final MeterRegistry meters;
    private final OutboxWriter outbox;
    private final SagaService saga;

    public PaymentService(
            PaymentRepository payments,
            IdempotentExecutor idempotency,
            PaymentProperties properties,
            ObjectMapper json,
            Clock clock,
            MeterRegistry meters,
            OutboxWriter outbox,
            SagaService saga) {
        this.outbox = outbox;
        this.saga = saga;
        this.payments = payments;
        this.idempotency = idempotency;
        this.properties = properties;
        this.json = json;
        this.clock = clock;
        this.meters = meters;
    }

    public IdempotentResult create(
            Caller caller,
            CreatePayment request,
            IdempotentCall call,
            Function<Payment, StoredResponse> render) {
        caller.requireApiKey();
        IdempotentResult result =
                idempotency.execute(
                        scope(caller, call),
                        call,
                        () -> {
                            Payment payment = newPayment(caller, request);
                            payments.saveAndFlush(payment);
                            // same transaction as the payment row and the idempotency record
                            outbox.append(
                                    PaymentEvents.created(payment, RequestIdFilter.current()));
                            if (request.confirm()) {
                                confirmNow(payment, caller, payment.getCreatedAt());
                            }
                            return payment;
                        },
                        render);
        if (!result.replayed()) {
            meters.counter("paystream.payments.transitions", "to", "CREATED").increment();
            if (request.confirm()) {
                meters.counter("paystream.payments.transitions", "to", "AUTHORIZATION_PENDING")
                        .increment();
            }
        }
        return result;
    }

    /**
     * The merchant sends the payment to the acquirer (Phase 7 §5.1). The answer comes later: the
     * payment is AUTHORIZATION_PENDING, and the saga's AuthorizePayment command is in the outbox,
     * in the same transaction (never a direct call to the bank: P7-13).
     */
    public IdempotentResult confirm(
            Caller caller,
            UUID paymentId,
            IdempotentCall call,
            Function<Payment, StoredResponse> render) {
        caller.requireApiKey();
        IdempotentResult result =
                withOneRetryOnConflict(
                        "confirm",
                        () ->
                                idempotency.execute(
                                        scope(caller, call),
                                        call,
                                        () -> {
                                            Payment p = loadForUpdate(caller, paymentId);
                                            confirmNow(p, caller, clock.instant());
                                            return p;
                                        },
                                        render));
        if (!result.replayed()) {
            meters.counter("paystream.payments.transitions", "to", "AUTHORIZATION_PENDING")
                    .increment();
        }
        return result;
    }

    /**
     * The merchant captures a MANUAL payment (design §5.1, P7-12): CAPTURE_PENDING, {@code
     * payment.capture_pending} and the capture command in one transaction; the bank's answer comes
     * later. {@code amount} null = everything authorized.
     */
    public IdempotentResult capture(
            Caller caller,
            UUID paymentId,
            Long amount,
            IdempotentCall call,
            Function<Payment, StoredResponse> render) {
        caller.requireApiKey();
        IdempotentResult result =
                withOneRetryOnConflict(
                        "capture",
                        () ->
                                idempotency.execute(
                                        scope(caller, call),
                                        call,
                                        () -> {
                                            Payment p = loadForUpdate(caller, paymentId);
                                            Instant now = clock.instant();
                                            long captureAmount =
                                                    amount != null
                                                            ? amount
                                                            : p.amountAuthorized().minorUnits();
                                            p.requestCapture(captureAmount, actor(caller), now);
                                            payments.flush();
                                            String correlationId = RequestIdFilter.current();
                                            outbox.append(
                                                    PaymentEvents.capturePending(
                                                            p, captureAmount, correlationId, null));
                                            saga.capture(p, captureAmount, now, correlationId);
                                            return p;
                                        },
                                        render));
        if (!result.replayed()) {
            meters.counter("paystream.payments.transitions", "to", "CAPTURE_PENDING").increment();
        }
        return result;
    }

    private void confirmNow(Payment p, Caller caller, Instant now) {
        p.confirm(actor(caller), now);
        // Flush: the versioned UPDATE runs now (a concurrent change fails here), and the event and
        // the command carry the new version.
        payments.flush();
        String correlationId = RequestIdFilter.current();
        outbox.append(PaymentEvents.authorizationPending(p, correlationId));
        saga.start(p, now, correlationId);
    }

    private Payment newPayment(Caller caller, CreatePayment request) {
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
        return Payment.create(
                caller.merchantId(),
                caller.mode() == ApiKeyMode.LIVE,
                details,
                actor(caller),
                clock.instant(),
                properties.expireAfter());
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
     *
     * <p>The retry wraps the whole idempotent execution, so a second attempt re-runs the work
     * <i>and</i> the record insert, and first checks whether a same-key request has meanwhile
     * committed (then it replays that instead).
     */
    public IdempotentResult cancel(
            Caller caller,
            UUID paymentId,
            CancellationReason reason,
            IdempotentCall call,
            Function<Payment, StoredResponse> render) {
        caller.requireApiKey();
        IdempotentResult result =
                withOneRetryOnConflict(
                        "cancel",
                        () ->
                                idempotency.execute(
                                        scope(caller, call),
                                        call,
                                        () -> {
                                            Payment p = loadForUpdate(caller, paymentId);
                                            var previous = p.getStatus();
                                            Instant now = clock.instant();
                                            boolean holdToRelease =
                                                    p.cancel(reason, actor(caller), now);
                                            // Flush: runs the versioned UPDATE now (a concurrent
                                            // change fails here) and gives the event the new
                                            // version.
                                            payments.flush();
                                            String correlationId = RequestIdFilter.current();
                                            outbox.append(
                                                    PaymentEvents.cancelled(
                                                            p, previous, correlationId));
                                            if (holdToRelease) { // P7-6: CANCELLED now, void after
                                                saga.releaseHold(p, now, correlationId);
                                            }
                                            return p;
                                        },
                                        render));
        if (!result.replayed()) {
            meters.counter("paystream.payments.transitions", "to", "CANCELLED").increment();
        }
        return result;
    }

    /**
     * The retry wraps the whole idempotent execution: a second attempt re-reads the payment and
     * re-applies the rule (which now answers truthfully, e.g. "payment is EXPIRED"), and first
     * checks whether a same-key request has meanwhile committed (then it replays that instead).
     */
    private IdempotentResult withOneRetryOnConflict(
            String operation, Supplier<IdempotentResult> work) {
        for (int attempt = 1; ; attempt++) {
            try {
                return work.get();
            } catch (ConcurrencyFailureException e) {
                // optimistic conflict, or a lock wait timeout / deadlock victim: both transient
                meters.counter("paystream.payments.optimistic.conflicts", "operation", operation)
                        .increment();
                if (attempt == 2) {
                    throw new PaystreamException(
                            ErrorCode.CONCURRENT_MODIFICATION,
                            "The payment was modified concurrently; retry the request.");
                }
            }
        }
    }

    private static IdempotencyScope scope(Caller caller, IdempotentCall call) {
        return new IdempotencyScope(
                caller.merchantId(), caller.mode() == ApiKeyMode.LIVE, call.key());
    }

    /**
     * For a change: the row is locked until commit (see {@link
     * PaymentRepository#findByIdForUpdate}).
     */
    private Payment loadForUpdate(Caller caller, UUID paymentId) {
        return owned(caller, payments.findByIdForUpdate(paymentId));
    }

    private Payment loadOwned(Caller caller, UUID paymentId) {
        return owned(caller, payments.findById(paymentId));
    }

    private static Payment owned(Caller caller, java.util.Optional<Payment> loaded) {
        Payment p =
                loaded.filter(found -> found.getMerchantId().equals(caller.merchantId()))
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
