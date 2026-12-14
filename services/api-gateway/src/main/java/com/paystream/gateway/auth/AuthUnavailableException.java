package com.paystream.gateway.auth;

/**
 * A credential could not be checked because a dependency (merchant-service) failed. Not the same as
 * "invalid": the answer is 503 (retry later), never 401 (your key is wrong).
 */
public class AuthUnavailableException extends RuntimeException {

    public AuthUnavailableException(String message, Throwable cause) {
        super(message, cause);
    }
}
