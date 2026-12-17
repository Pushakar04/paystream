package com.paystream.payment.saga;

import com.paystream.events.DecodeResult;
import com.paystream.events.EventCodec;
import com.paystream.payment.refund.RefundProcess;
import com.paystream.payment.refund.RefundProcessor;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.springframework.kafka.listener.MessageListener;

/**
 * One reply at a time per partition (key = payment id), so one payment's replies are handled in
 * order. The offset is committed after {@link SagaService#onReply} committed its transaction.
 *
 * <p>Refund replies go to {@link RefundProcessor} (Phase 9 design §2.3): same topic, same group,
 * same inbox; dispatched by operation.
 */
public class ReplyListener implements MessageListener<String, byte[]> {

    private final EventCodec codec;
    private final SagaService service;
    private final RefundProcessor refunds;

    public ReplyListener(EventCodec codec, SagaService service, RefundProcessor refunds) {
        this.codec = codec;
        this.service = service;
        this.refunds = refunds;
    }

    @Override
    public void onMessage(ConsumerRecord<String, byte[]> record) {
        switch (codec.decode(record.value())) {
            case DecodeResult.Decoded(var envelope) -> {
                if (RefundProcess.isRefundReply(envelope.data())) {
                    refunds.onReply(envelope);
                } else {
                    service.onReply(envelope);
                }
            }
            // A reply type this build doesn't know: don't guess. Dead-lettered; the saga goes
            // overdue and the runbook says to deploy the newer consumer, then replay.
            case DecodeResult.Unknown u ->
                    throw new SagaViolationException(
                            "unknown reply " + u.eventType() + " v" + u.eventVersion());
            case DecodeResult.Malformed m ->
                    throw new SagaViolationException("malformed reply: " + m.reason());
        }
    }
}
