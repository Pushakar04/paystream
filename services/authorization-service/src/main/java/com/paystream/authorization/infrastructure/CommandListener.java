package com.paystream.authorization.infrastructure;

import com.paystream.authorization.application.CommandHandler;
import com.paystream.authorization.application.RejectedCommandException;
import com.paystream.events.DecodeResult;
import com.paystream.events.EventCodec;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.springframework.kafka.listener.MessageListener;

/**
 * One command at a time per partition, so one payment's commands are handled in order. The offset
 * is committed after this returns, i.e. after TX2 put the reply in the outbox.
 */
public class CommandListener implements MessageListener<String, byte[]> {

    private final EventCodec codec;
    private final CommandHandler handler;

    public CommandListener(EventCodec codec, CommandHandler handler) {
        this.codec = codec;
        this.handler = handler;
    }

    @Override
    public void onMessage(ConsumerRecord<String, byte[]> record) {
        switch (codec.decode(record.value())) {
            case DecodeResult.Decoded(var envelope) -> handler.handle(envelope);
            // A newer command version than this build knows: don't guess, dead-letter it. The
            // saga goes overdue and the runbook says to deploy the newer consumer, then replay.
            case DecodeResult.Unknown u ->
                    throw new RejectedCommandException(
                            "unknown command " + u.eventType() + " v" + u.eventVersion());
            case DecodeResult.Malformed m ->
                    throw new RejectedCommandException("malformed command: " + m.reason());
        }
    }
}
