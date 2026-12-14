package com.paystream.payment.idempotency;

/**
 * The fast path in front of MySQL (design §2.7): a short lease per key, so concurrent duplicates
 * get an instant 409 instead of each holding a database connection while they wait on the same
 * index lock.
 *
 * <p><b>Never trusted for correctness.</b> Every method may fail to reach the store; then it
 * reports {@link Acquire.Unavailable} or does nothing, and the caller carries on with MySQL alone.
 */
public interface IdempotencyLeases {

    /** Outcome of trying to take the lease for a key. */
    sealed interface Acquire {

        /** This request owns the key; {@code token} proves it on release. */
        record Acquired(String token) implements Acquire {}

        /** Someone already holds or completed the key. */
        record Held(boolean completed, String fingerprint) implements Acquire {}

        /** Redis can't be reached (or is too slow): use MySQL alone. */
        record Unavailable() implements Acquire {}
    }

    Acquire tryAcquire(IdempotencyScope scope, String fingerprint);

    /** After commit: remember the key as completed. Best effort. */
    void complete(IdempotencyScope scope, String fingerprint);

    /** After a failure: free the key, but only if this request still owns it. Best effort. */
    void release(IdempotencyScope scope, String token);
}
