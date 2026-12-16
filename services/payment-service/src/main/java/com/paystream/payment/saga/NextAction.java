package com.paystream.payment.saga;

/** What {@code next_action_at} means for a saga (design §2.10, as built §14.2). */
public enum NextAction {
    /** Send the step's next command then: the next inquiry, or the void again. */
    SEND,
    /**
     * A reply is expected by then. Nothing is sent when it passes (P7-3: no timed resends): the
     * saga only counts as overdue.
     */
    AWAIT
}
