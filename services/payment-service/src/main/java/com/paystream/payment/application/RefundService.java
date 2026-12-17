package com.paystream.payment.application;

import com.paystream.common.error.ErrorCode;
import com.paystream.common.error.PaystreamException;
import com.paystream.outbox.OutboxWriter;
import com.paystream.payment.application.events.PaymentEvents;
import com.paystream.payment.domain.Payment;
import com.paystream.payment.domain.Refund;
import com.paystream.payment.idempotency.IdempotentCall;
import com.paystream.payment.idempotency.IdempotentExecutor;
import com.paystream.payment.idempotency.IdempotentResult;
import com.paystream.payment.idempotency.StoredResponse;
import com.paystream.payment.infrastructure.PaymentRepository;
import com.paystream.payment.infrastructure.RefundRepository;
import com.paystream.payment.refund.RefundProcessor;
import com.paystream.security.Caller;
import com.paystream.web.RequestIdFilter;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.time.Instant;
import java.util.UUID;
import java.util.function.Function;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;

/**
 * Refund use cases (Phase 9 design §2.2, P9-1). Create: API keys only (like capture). Retrieve: API
 * keys of the same mode and dashboard users of the merchant.
 *
 * <p><b>Concurrent refunds never exceed the captured amount</b> (the phase's first exit criterion):
 * the payment row is locked ({@code SELECT … FOR UPDATE}) before the rule is checked, so refunds of
 * one payment decide one after the other, and each sees the amounts the previous ones reserved. In
 * one transaction: the reservation on the payment, the refund row, {@code refund.created}, and the
 * idempotency record, and the command to the bank (9b): the refund can't be created without being
 * sent, nor sent without existing.
 */
@Service
public class RefundService {

    private final PaymentRepository payments;
    private final RefundRepository refunds;
    private final IdempotentExecutor idempotency;
    private final OutboxWriter outbox;
    private final RefundProcessor processor;
    private final ObjectMapper json;
    private final Clock clock;
    private final MeterRegistry meters;
    private final LoadShedder shedder;

    public RefundService(
            PaymentRepository payments,
            RefundRepository refunds,
            IdempotentExecutor idempotency,
            OutboxWriter outbox,
            RefundProcessor processor,
            ObjectMapper json,
            Clock clock,
            MeterRegistry meters,
            LoadShedder shedder) {
        this.shedder = shedder;
        this.payments = payments;
        this.refunds = refunds;
        this.idempotency = idempotency;
        this.outbox = outbox;
        this.processor = processor;
        this.json = json;
        this.clock = clock;
        this.meters = meters;
    }

    public IdempotentResult create(
            Caller caller,
            UUID paymentId,
            CreateRefund request,
            IdempotentCall call,
            Function<Refund, StoredResponse> render) {
        caller.requireApiKey();
        // Validated before any lock is taken: a bad request costs no wait.
        String metadataJson = MerchantRequests.metadataJson(json, request.metadata());
        IdempotentResult result =
                MerchantRequests.withOneRetryOnConflict(
                        meters,
                        "refund",
                        () ->
                                idempotency.execute(
                                        MerchantRequests.scope(caller, call),
                                        call,
                                        () -> {
                                            shedder.requireAccepting("refund");
                                            return reserve(
                                                    caller, paymentId, request, metadataJson);
                                        },
                                        render));
        if (!result.replayed()) {
            meters.counter("paystream.refunds.created").increment();
        }
        return result;
    }

    private Refund reserve(
            Caller caller, UUID paymentId, CreateRefund request, String metadataJson) {
        Payment p =
                payments.findByIdForUpdate(paymentId)
                        .orElseThrow(() ->
                                new PaystreamException(
                                        ErrorCode.RESOURCE_NOT_FOUND, "Payment not found."));
        MerchantRequests.requireVisible(caller, p.getMerchantId(), p.isLivemode(), "Payment");
        Instant now = clock.instant();
        Refund refund = p.reserveRefund(request.amount(), request.reason(), metadataJson, now);
        refunds.save(refund);
        // Flush: the payment's versioned UPDATE runs now, so the event carries its new version;
        // chk_pay_refunded and the refund's constraints are checked here, not at commit.
        payments.flush();
        String correlationId = RequestIdFilter.current();
        outbox.append(PaymentEvents.refundCreated(p, refund, correlationId));
        processor.start(p, refund, now, correlationId);
        return refund;
    }

    public Refund get(Caller caller, UUID refundId) {
        if (!caller.isApiKey() && !caller.isUser()) {
            throw new PaystreamException(ErrorCode.FORBIDDEN, "Refunds are merchant resources.");
        }
        Refund r =
                refunds.findById(refundId)
                        .orElseThrow(() ->
                                new PaystreamException(
                                        ErrorCode.RESOURCE_NOT_FOUND, "Refund not found."));
        MerchantRequests.requireVisible(caller, r.getMerchantId(), r.isLivemode(), "Refund");
        return r;
    }
}
