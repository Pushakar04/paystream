package com.paystream.payment.resolution;

import com.paystream.events.DecodeResult;
import com.paystream.events.EventCodec;
import com.paystream.events.EventType;
import com.paystream.events.reconciliation.OutcomeResolvedV1;
import com.paystream.payment.refund.RefundProcessor;
import com.paystream.payment.saga.SagaService;
import com.paystream.payment.saga.SagaViolationException;
import io.micrometer.core.instrument.MeterRegistry;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.springframework.kafka.listener.MessageListener;

/**
 * Reads {@code paystream.reconciliation.events.v1} and hands each {@code
 * reconciliation.outcome_resolved} to the refund process or the saga (Phase 9d, design §15).
 *
 * <p>The topic carries other reconciliation events too ({@code discrepancy_detected}, and types a
 * later phase may add): they are not addressed to this service and are skipped, counted. Only an
 * {@code outcome_resolved} of a version this build doesn't know is dead-lettered: that one may be
 * an answer we need, and guessing is worse than waiting for the newer consumer and a replay.
 */
public class ResolutionListener implements MessageListener<String, byte[]> {

    private static final String RESOLVED = EventType.OUTCOME_RESOLVED_V1.type();

    private final EventCodec codec;
    private final SagaService sagas;
    private final RefundProcessor refunds;
    private final MeterRegistry meters;

    public ResolutionListener(
            EventCodec codec, SagaService sagas, RefundProcessor refunds, MeterRegistry meters) {
        this.codec = codec;
        this.sagas = sagas;
        this.refunds = refunds;
        this.meters = meters;
    }

    @Override
    public void onMessage(ConsumerRecord<String, byte[]> record) {
        switch (codec.decode(record.value())) {
            case DecodeResult.Decoded(var envelope) -> {
                if (!(envelope.data() instanceof OutcomeResolvedV1 resolution)) {
                    skipped(envelope.eventType());
                } else if (Resolutions.isRefund(resolution)) {
                    refunds.onResolution(envelope);
                } else {
                    sagas.onResolution(envelope, Resolutions.answer(resolution));
                }
            }
            case DecodeResult.Unknown u -> {
                if (u.eventType().equals(RESOLVED)) {
                    throw new SagaViolationException(
                            "unknown resolution " + u.eventType() + " v" + u.eventVersion());
                }
                skipped(u.eventType());
            }
            case DecodeResult.Malformed m ->
                    throw new SagaViolationException(
                            "malformed reconciliation event: " + m.reason());
        }
    }

    private void skipped(String type) {
        meters.counter("paystream.resolutions.skipped", "type", type).increment();
    }
}
