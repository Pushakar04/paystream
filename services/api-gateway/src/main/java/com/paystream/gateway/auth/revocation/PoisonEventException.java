package com.paystream.gateway.auth.revocation;

/**
 * A message on our own topic that can never be processed: it doesn't decode. Retrying won't help,
 * so the L2 cleaner sends it to the dead-letter topic at once (Phase 6, §2.8).
 */
public class PoisonEventException extends RuntimeException {

    public PoisonEventException(String reason) {
        super(reason);
    }
}
