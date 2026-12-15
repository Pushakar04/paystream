package com.paystream.gateway.auth.revocation;

/**
 * Redis could not delete a revoked key's shared (L2) entry. Transient by definition: the L2 cleaner
 * retries it with backoff for as long as it takes (Phase 6, §2.8). It is the <b>only</b> exception
 * that is retried; anything else is sent to the dead-letter topic.
 */
public class CacheUnavailableException extends RuntimeException {

    public CacheUnavailableException(String message, Throwable cause) {
        super(message, cause);
    }
}
