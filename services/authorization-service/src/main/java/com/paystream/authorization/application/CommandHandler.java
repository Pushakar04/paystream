package com.paystream.authorization.application;

import com.paystream.events.EventEnvelope;
import com.paystream.events.authorization.AuthorizePaymentV1;
import com.paystream.events.authorization.CapturePaymentV1;
import com.paystream.events.authorization.InquireStatusV1;
import com.paystream.events.authorization.RefundPaymentV1;
import com.paystream.events.authorization.VoidAuthorizationV1;

/** Dispatches a decoded command to {@link AttemptService}. Anything else on the topic is a bug. */
public class CommandHandler {

    private final AttemptService attempts;

    public CommandHandler(AttemptService attempts) {
        this.attempts = attempts;
    }

    public void handle(EventEnvelope command) {
        switch (command.data()) {
            case AuthorizePaymentV1 c -> attempts.authorize(command, c);
            case CapturePaymentV1 c -> attempts.capture(command, c);
            case VoidAuthorizationV1 c -> attempts.voidAuthorization(command, c);
            case RefundPaymentV1 c -> attempts.refund(command, c);
            case InquireStatusV1 c -> attempts.inquire(command, c);
            default ->
                    throw new RejectedCommandException(
                            command.eventType()
                                    + " is not a command authorization-service handles");
        }
    }
}
